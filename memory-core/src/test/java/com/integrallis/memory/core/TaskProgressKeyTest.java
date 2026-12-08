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

import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.MemoryGovernor;
import com.integrallis.memory.api.model.AuthoredStatus;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.api.temporal.InvalidationClaim;
import com.integrallis.memory.api.temporal.InvalidationReason;
import com.integrallis.memory.core.types.AgentTypes;
import com.integrallis.memory.core.types.TaskGraph;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * #614 item 2: a task's progress has its own key, {@link TaskGraph#PROGRESS_KEY}, apart from the
 * authored lifecycle's {@code status} (#58). For one release a task's {@code status} holding a
 * progress value is accepted on input and moved to the progress key at admission; stored tasks are
 * migrated once by {@link MemoryStore#migrateTaskProgress}; and the board still reads an unmigrated
 * task's legacy status.
 */
class TaskProgressKeyTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant T1 = Instant.parse("2026-03-02T00:00:00Z");

  private MemoryStore store;
  private int axis;

  @BeforeEach
  void setUp() {
    store =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(8),
            null,
            RetrievalSettings.defaults().semanticOnly());
  }

  @AfterEach
  void tearDown() {
    store.close();
  }

  private float[] vector() {
    var v = new float[8];
    v[axis++ % 8] = 1;
    return v;
  }

  private static MemoryRecord task(String id, Map<String, String> fields) {
    var metadata = new HashMap<>(fields);
    metadata.put("authority", "HUMAN");
    metadata.putIfAbsent("taskId", id);
    return MemoryRecord.create(id, SCOPE, AgentTypes.TASK, "Task " + id + ".", metadata, T0);
  }

  private MemoryRecord admit(MemoryRecord record) {
    store.admit(
        record,
        vector(),
        AdmissionSettings.defaults(),
        MemoryGovernor.none(),
        record.validity().recordedAt(),
        MemoryStore.CandidateAccess.system("test"));
    return store.get(SCOPE, record.id()).orElseThrow();
  }

  @Test
  void progressHasItsOwnKeyBesideTheAuthoredLifecycle() {
    assertThat(TaskGraph.PROGRESS_KEY).isNotEqualTo(AuthoredStatus.KEY);
    var stored =
        admit(task("ship", Map.of(TaskGraph.PROGRESS_KEY, "in-progress", "status", "deprecated")));
    assertThat(stored.metadata())
        .containsEntry(TaskGraph.PROGRESS_KEY, "in-progress")
        .containsEntry(AuthoredStatus.KEY, "deprecated");
    assertThat(AuthoredStatus.of(stored.metadata())).contains(AuthoredStatus.DEPRECATED);
    var board = TaskGraph.of(store.records(SCOPE), T1);
    assertThat(board.task("ship").orElseThrow().status()).isEqualTo(TaskGraph.Status.IN_PROGRESS);
    assertThat(board.problems()).isEmpty();
  }

  @Test
  void aLegacyStatusHoldingProgressIsMovedToTheProgressKeyOnInput() {
    var stored = admit(task("legacy-input", Map.of("status", "done")));
    assertThat(stored.metadata())
        .containsEntry(TaskGraph.PROGRESS_KEY, "done")
        .doesNotContainKey(AuthoredStatus.KEY);
  }

  @Test
  void aProgressOrLegacyStatusTheBoardCannotReadIsRefused() {
    assertThatThrownBy(() -> admit(task("bad-1", Map.of(TaskGraph.PROGRESS_KEY, "banana"))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("open, in-progress or done");
    assertThatThrownBy(() -> admit(task("bad-2", Map.of("status", "banana"))))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(store.get(SCOPE, "bad-1")).isEmpty();
    assertThat(store.get(SCOPE, "bad-2")).isEmpty();
  }

  @Test
  void storedTasksAreMigratedOnceAndOnlyTheirProgressMoves() {
    // Stored before the key existed, through the direct write: a current task, a closed one, a
    // task whose status is an authored lifecycle, and a note whose status is not a task's.
    store.remember(task("old-open", Map.of("status", "in-progress")), vector());
    store.remember(task("old-closed", Map.of("status", "done")), vector());
    store.invalidate(
        SCOPE, "old-closed", InvalidationClaim.of(T1, InvalidationReason.RETRACTED, "jordan", T1));
    store.remember(task("old-lifecycle", Map.of("status", "deprecated")), vector());
    store.remember(
        MemoryRecord.create(
            "note", SCOPE, "semantic", "The runbook is a draft.", Map.of("status", "draft"), T0),
        vector());
    // Read before migrating: the board reads the legacy key.
    assertThat(TaskGraph.of(store.records(SCOPE), T0).task("old-open").orElseThrow().status())
        .isEqualTo(TaskGraph.Status.IN_PROGRESS);

    assertThat(store.migrateTaskProgress()).isEqualTo(2);

    assertThat(store.get(SCOPE, "old-open").orElseThrow().metadata())
        .containsEntry(TaskGraph.PROGRESS_KEY, "in-progress")
        .doesNotContainKey("status");
    var closed = store.get(SCOPE, "old-closed").orElseThrow();
    assertThat(closed.metadata()).containsEntry(TaskGraph.PROGRESS_KEY, "done");
    assertThat(closed.validity().isOpenValidity()).isFalse();
    assertThat(store.get(SCOPE, "old-lifecycle").orElseThrow().metadata())
        .containsEntry("status", "deprecated")
        .doesNotContainKey(TaskGraph.PROGRESS_KEY);
    assertThat(store.get(SCOPE, "note").orElseThrow().metadata()).containsEntry("status", "draft");
    assertThat(TaskGraph.of(store.records(SCOPE), T0).task("old-open").orElseThrow().status())
        .isEqualTo(TaskGraph.Status.IN_PROGRESS);

    // Once: a second run finds the marker and moves nothing, even a task planted since.
    store.remember(task("later", Map.of("status", "open")), vector());
    assertThat(store.migrateTaskProgress()).isZero();
  }
}
