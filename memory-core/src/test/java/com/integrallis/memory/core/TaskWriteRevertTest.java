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

import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.MemoryGovernor;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * #293, experiment X3 (deterministic, no model): undoing a failed task's direct writes with the
 * only tool there is today, {@code invalidate}, leaves the belief the task superseded closed, so
 * after the undo neither the task's claim nor the original is current.
 *
 * <p>This test fails until a compensating revert exists. The issue's design is a {@code revertTask}
 * in the {@code revertPredicateConsolidation} pattern that restores the superseded belief as a new
 * version; the assertions below hold for any correct undo.
 */
class TaskWriteRevertTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan").withAgent("coder");
  private static final Instant T0 = Instant.parse("2026-03-02T00:00:00Z");
  private static final Instant T1 = Instant.parse("2026-03-03T00:00:00Z");
  private static final Instant T2 = Instant.parse("2026-03-04T00:00:00Z");

  private static MemoryRecord claim(String id, String value, Instant at) {
    return MemoryRecord.create(
        id,
        SCOPE,
        MemoryType.SEMANTIC,
        value,
        Map.of("subject", "build", "predicate", "command", "cardinality", "one"),
        at);
  }

  @Test
  void retiringATasksSupersedingWriteLeavesTheEarlierBeliefCurrentAgain() {
    try (var store =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(3),
            new Bm25TextIndex(),
            RetrievalSettings.defaults())) {
      var settings = AdmissionSettings.defaults();
      store.admit(
          claim("A", "./gradlew build", T0),
          new float[] {1, 0, 0},
          settings,
          MemoryGovernor.none(),
          T0,
          com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
              "test: writes the engine directly"));
      // The task, started at T1: B supersedes A, C is new.
      store.admit(
          claim("B", "make all", T1),
          new float[] {0, 1, 0},
          settings,
          MemoryGovernor.none(),
          T1,
          com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
              "test: writes the engine directly"));
      store.admit(
          MemoryRecord.create("C", SCOPE, MemoryType.SEMANTIC, "CI runs on Fridays.", Map.of(), T1),
          new float[] {0, 0, 1},
          settings,
          MemoryGovernor.none(),
          T1,
          com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
              "test: writes the engine directly"));
      assertThat(store.get(SCOPE, "A").orElseThrow().validity().isOpenValidity()).isFalse();

      // The task failed: revert everything it wrote.
      store.revertRecords(SCOPE, java.util.List.of("B", "C"), "jordan", T2);

      var current =
          store.history(SCOPE, "build", "command").stream()
              .filter(r -> r.validity().isOpenValidity())
              .map(MemoryRecord::content)
              .toList();
      assertThat(current)
          .as("after undoing the task, the belief it superseded is current again")
          .containsExactly("./gradlew build");
    }
  }
}
