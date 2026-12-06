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

import com.integrallis.memory.api.admission.AdmissionDecision;
import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.Repetitions;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.core.types.TypeDecay;
import com.integrallis.memory.core.types.TypeRegistry;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * #85, owner decision "all three": "strengthen on repetition" as an admission counter. Off by
 * default, a repeated statement is an exact duplicate and nothing is written, as before. On, the
 * incumbent counts the repetition ({@link Repetitions#KEY}, outside content identity, so it stays
 * the same memory) and decays more slowly for it: each repetition adds one half-life's worth of
 * strength and restarts the decay clock.
 */
class RepetitionCounterTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T09:00:00Z");

  private final MemoryStore store =
      new MemoryStore(
          new InMemoryDocumentStore(),
          new BruteForceVectorIndex(3),
          null,
          RetrievalSettings.defaults().semanticOnly());

  @AfterEach
  void tearDown() {
    store.close();
  }

  private AdmissionDecision say(String id, String text, float[] vector, Instant at) {
    return store.admit(
        MemoryRecord.create(id, SCOPE, "episodic", text, Map.of("authority", "HUMAN"), at),
        vector,
        AdmissionSettings.defaults(),
        d -> {},
        at,
        MemoryStore.CandidateAccess.system("test: writes the engine directly"));
  }

  @Test
  void offByDefaultARepetitionWritesNothing() {
    say("tea", "Jordan prefers oolong tea.", new float[] {1, 0, 0}, T0);
    var before = store.get(SCOPE, "tea").orElseThrow();

    var again =
        say("tea-2", "Jordan prefers oolong tea.", new float[] {1, 0, 0}, T0.plusSeconds(60));

    assertThat(store.repetitionCounter()).isFalse();
    assertThat(again).isInstanceOf(AdmissionDecision.ExactDuplicate.class);
    assertThat(store.get(SCOPE, "tea").orElseThrow()).isEqualTo(before);
    assertThat(Repetitions.count(before.metadata())).isZero();
  }

  @Test
  void onEachRepetitionIsCountedOnTheSameMemory() {
    store.repetitionCounter(true);
    say("tea", "Jordan prefers oolong tea.", new float[] {1, 0, 0}, T0);
    var hash = store.get(SCOPE, "tea").orElseThrow().contentHash();

    var second =
        say("tea-2", "Jordan prefers oolong tea.", new float[] {1, 0, 0}, T0.plusSeconds(60));
    var third =
        say("tea-3", "Jordan prefers oolong tea.", new float[] {1, 0, 0}, T0.plusSeconds(120));

    assertThat(second).isInstanceOf(AdmissionDecision.ExactDuplicate.class);
    assertThat(third).isInstanceOf(AdmissionDecision.ExactDuplicate.class);
    var tea = store.get(SCOPE, "tea").orElseThrow();
    assertThat(Repetitions.count(tea.metadata())).isEqualTo(2);
    assertThat(Repetitions.lastRepeatedAt(tea.metadata())).contains(T0.plusSeconds(120));
    // Outside content identity: still one memory, still deduplicating.
    assertThat(tea.contentHash()).isEqualTo(hash);
    assertThat(store.get(SCOPE, "tea-2")).isEmpty();
    assertThat(store.records(SCOPE)).hasSize(1);
  }

  /**
   * What the counter is for: under a decaying type, a memory said three times survives a pass that
   * retires one said once; with the counter off both are retired. The issue's AblationTest shape.
   */
  @Test
  void aRepeatedMemoryOutlivesAnUnrepeatedOneUnderDecayAndOnlyWithTheCounterOn() {
    assertThat(survivors(true)).containsExactly("tea");
    assertThat(survivors(false)).isEmpty();
  }

  /**
   * Review of #601: a count too large for the half-life multiplication saturates instead of
   * throwing, so one record cannot abort a maintenance pass over the whole segment.
   */
  @Test
  void anOverflowingCountSaturatesAndMaintenanceStillRuns() {
    store.remember(
        MemoryRecord.create(
            "huge",
            SCOPE,
            "episodic",
            "Jordan prefers oolong tea.",
            Map.of("authority", "HUMAN", Repetitions.KEY, String.valueOf(Long.MAX_VALUE)),
            T0),
        new float[] {1, 0, 0});
    var registry =
        TypeDecay.parse("episodic=half-life:PT1H,floor:0.1").applyTo(TypeRegistry.withBuiltIns());
    var now = T0.plus(Duration.ofDays(2));

    new LifecycleMaintenance(registry, "maintenance").maintain(store, SCOPE, now);

    assertThat(store.get(SCOPE, "huge").orElseThrow().validity().isOpenValidity()).isTrue();
  }

  private static List<String> survivors(boolean counter) {
    try (var store =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(3),
            null,
            RetrievalSettings.defaults().semanticOnly())) {
      store.repetitionCounter(counter);
      for (var at : List.of(T0, T0.plusSeconds(60), T0.plusSeconds(120))) {
        store.admit(
            MemoryRecord.create(
                "tea-" + at.getEpochSecond(),
                SCOPE,
                "episodic",
                "Jordan prefers oolong tea.",
                Map.of("authority", "HUMAN"),
                at),
            new float[] {1, 0, 0},
            AdmissionSettings.defaults(),
            d -> {},
            at,
            MemoryStore.CandidateAccess.system("test: writes the engine directly"));
      }
      store.admit(
          MemoryRecord.create(
              "lunch", SCOPE, "episodic", "Lunch with Kim.", Map.of("authority", "HUMAN"), T0),
          new float[] {0, 1, 0},
          AdmissionSettings.defaults(),
          d -> {},
          T0,
          MemoryStore.CandidateAccess.system("test: writes the engine directly"));
      // Importance 0.5 under a 24-hour half-life falls below 0.1 after about 2.3 days; three
      // statements triple the half-life, which keeps the repeated memory above the floor at 3 days.
      var registry =
          TypeDecay.parse("episodic=half-life:PT24H,floor:0.1")
              .applyTo(TypeRegistry.withBuiltIns());
      var now = T0.plus(Duration.ofDays(3));
      new LifecycleMaintenance(registry, "maintenance").maintain(store, SCOPE, now);
      return store.recall(SCOPE, new float[] {1, 1, 0}, 10, MemoryFilter.any(), now).stream()
          .map(MemoryRecord::id)
          .map(id -> id.startsWith("tea") ? "tea" : id)
          .toList();
    }
  }
}
