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

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The second temporal axis: what the system <em>knew</em>, as distinct from what was <em>true</em>.
 *
 * <p>{@code MemoryFilter} has carried {@code knownAt} since it was written and, until 2026-09-07,
 * <b>nothing consulted it</b>. A caller could set it and receive a confident answer to a question
 * it had not asked — the same defect class as a stage that never runs, which is what {@code
 * AblationTest} exists to prevent on the retrieval switches. This pins the fix.
 *
 * <p>The distinction is where an audit lives. A fact can have been true all along and only recorded
 * on Tuesday; "why did the agent not know this on Monday" is answerable only by transaction time.
 */
class KnownAtRecallTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant MONDAY = Instant.parse("2026-03-02T00:00:00Z");
  private static final Instant TUESDAY = Instant.parse("2026-03-03T00:00:00Z");
  private static final Instant WEDNESDAY = Instant.parse("2026-03-04T00:00:00Z");

  private MemoryStore store() {
    var store =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(3),
            new Bm25TextIndex(),
            RetrievalSettings.defaults().hybrid());
    // Recorded on Tuesday. Whether it was TRUE earlier is a different question from whether the
    // system had it, and that is the whole point of the axis.
    store.remember(
        MemoryRecord.create(
            "tuesday-fact",
            SCOPE,
            MemoryType.SEMANTIC,
            "quarterly revenue report",
            Map.of(),
            TUESDAY),
        new float[] {0, 0, 1});
    return store;
  }

  private List<String> recallKnownAt(Instant knownAt) {
    try (var store = store()) {
      return store
          .recall(
              SCOPE,
              "quarterly revenue report",
              new float[] {0, 0, 1},
              10,
              MemoryFilter.any().withKnownAt(knownAt),
              WEDNESDAY)
          .stream()
          .map(MemoryRecord::id)
          .toList();
    }
  }

  @Test
  @DisplayName("a memory recorded on Tuesday was not known on Monday")
  void notYetKnown() {
    assertThat(recallKnownAt(MONDAY)).isEmpty();
  }

  @Test
  @DisplayName("the same memory is known on Wednesday")
  void knownAfterwards() {
    assertThat(recallKnownAt(WEDNESDAY)).containsExactly("tuesday-fact");
  }

  @Test
  @DisplayName("without the filter the memory is returned, so the axis is opt-in")
  void unsetChangesNothing() {
    try (var store = store()) {
      var all =
          store
              .recall(
                  SCOPE,
                  "quarterly revenue report",
                  new float[] {0, 0, 1},
                  10,
                  MemoryFilter.any(),
                  WEDNESDAY)
              .stream()
              .map(MemoryRecord::id)
              .toList();
      assertThat(all).containsExactly("tuesday-fact");
    }
  }
}
