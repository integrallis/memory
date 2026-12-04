/*
 * Copyright 2026 Integrallis Software, LLC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.integrallis.memory.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.model.Derivation;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** #265: a bounded fan-in folds n memories into ceil(n/m) summaries, each owning its sources. */
class CompactionFanInTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final float[] V = new float[] {1f};

  private static MemoryStore store() {
    return new MemoryStore(
        new InMemoryDocumentStore(),
        new BruteForceVectorIndex(1),
        null,
        RetrievalSettings.defaults().semanticOnly());
  }

  private static void seed(MemoryStore store, int n) {
    for (var i = 0; i < n; i++) {
      store.remember(
          MemoryRecord.create(
              "t" + i,
              SCOPE,
              MemoryType.EPISODIC,
              "turn " + i + " says fact-" + i,
              Map.of(WriteAuthority.KEY, WriteAuthority.HUMAN.name()),
              T0.plus(Duration.ofMinutes(i))),
          V);
    }
  }

  private static List<MemoryRecord> current(MemoryStore store, Instant at) {
    var out = new ArrayList<MemoryRecord>();
    for (var r : store.records(SCOPE)) {
      if (r.validity().isValidAt(at)) {
        out.add(r);
      }
    }
    return out;
  }

  @Test
  void unboundedFanInStillWritesOneSummaryOverEverything() {
    try (var store = store()) {
      seed(store, 5);
      var calls = new ArrayList<List<String>>();
      var stats =
          new Compaction("test")
              .consolidateOlderThan(
                  store,
                  SCOPE,
                  MemoryType.EPISODIC.id(),
                  Duration.ZERO,
                  2,
                  (texts, instruction) -> {
                    calls.add(texts);
                    return "summary of " + texts.size();
                  },
                  text -> V,
                  T0.plus(Duration.ofHours(1)));
      assertThat(stats.summariesWritten()).isEqualTo(1);
      assertThat(stats.consolidated()).isEqualTo(5);
      assertThat(calls).hasSize(1);
      assertThat(calls.getFirst()).hasSize(5);
      var alive = current(store, T0.plus(Duration.ofHours(2)));
      assertThat(alive).extracting(MemoryRecord::content).containsExactly("summary of 5");
    }
  }

  @Test
  void aFanInOfTwoWritesThreeSummariesForFiveMemoriesEachOwningItsSources() {
    try (var store = store()) {
      seed(store, 5);
      var calls = new ArrayList<List<String>>();
      var stats =
          new Compaction("test")
              .consolidateOlderThan(
                  store,
                  SCOPE,
                  MemoryType.EPISODIC.id(),
                  Duration.ZERO,
                  2,
                  (texts, instruction) -> {
                    calls.add(texts);
                    return String.join(" | ", texts);
                  },
                  text -> V,
                  T0.plus(Duration.ofHours(1)),
                  2);
      assertThat(stats.summariesWritten()).isEqualTo(3);
      assertThat(stats.consolidated()).isEqualTo(5);
      assertThat(calls).extracting(List::size).containsExactly(2, 2, 1);
      // Sources in recorded order, each summary deriving from exactly its own chunk.
      var alive = current(store, T0.plus(Duration.ofHours(2)));
      assertThat(alive).hasSize(3);
      var derived = alive.stream().map(r -> r.metadata().get(Derivation.DERIVED_FROM_KEY)).toList();
      assertThat(derived).containsExactlyInAnyOrder("t0,t1", "t2,t3", "t4");
      assertThat(alive.stream().map(MemoryRecord::id).distinct()).hasSize(3);
      // Every source is retired: none is current any more.
      assertThat(alive)
          .allMatch(
              r ->
                  "CONSOLIDATION"
                      .equals(
                          r.metadata()
                              .get(com.integrallis.memory.api.provenance.WriteAuthority.KEY)));
    }
  }

  @Test
  void aChunkWhoseSummaryFailsKeepsItsSourcesAndTheOthersStillFold() {
    try (var store = store()) {
      seed(store, 4);
      var stats =
          new Compaction("test")
              .consolidateOlderThan(
                  store,
                  SCOPE,
                  MemoryType.EPISODIC.id(),
                  Duration.ZERO,
                  2,
                  (texts, instruction) -> texts.getFirst().contains("turn 2") ? "" : "ok",
                  text -> V,
                  T0.plus(Duration.ofHours(1)),
                  2);
      assertThat(stats.summariesWritten()).isEqualTo(1);
      assertThat(stats.consolidated()).isEqualTo(2);
      var alive = current(store, T0.plus(Duration.ofHours(2)));
      assertThat(alive)
          .extracting(MemoryRecord::content)
          .containsExactlyInAnyOrder("ok", "turn 2 says fact-2", "turn 3 says fact-3");
    }
  }

  @Test
  void aNegativeFanInIsRefused() {
    try (var store = store()) {
      assertThatThrownBy(
              () ->
                  new Compaction("test")
                      .consolidateOlderThan(
                          store,
                          SCOPE,
                          MemoryType.EPISODIC.id(),
                          Duration.ZERO,
                          2,
                          (texts, instruction) -> "x",
                          text -> V,
                          T0,
                          -1))
          .isInstanceOf(IllegalArgumentException.class);
    }
  }
}
