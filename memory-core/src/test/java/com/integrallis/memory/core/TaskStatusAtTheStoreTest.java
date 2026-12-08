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
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.core.types.AgentTypes;
import com.integrallis.memory.core.types.TaskGraph;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Review of #643 (#614 item 2): a task's progress ({@link TaskGraph#PROGRESS_KEY}) is checked where
 * every admission ends, not only on REST, so the facade, MCP, OKF import and a library caller are
 * held to it alike. Only a status being set is checked: a task stored earlier with a status the
 * board cannot read does not make an update that leaves the status alone fail.
 */
class TaskStatusAtTheStoreTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant T1 = Instant.parse("2026-03-02T00:00:00Z");

  private MemoryStore store;

  @BeforeEach
  void setUp() {
    store =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(3),
            null,
            RetrievalSettings.defaults().semanticOnly());
  }

  @AfterEach
  void tearDown() {
    store.close();
  }

  private static MemoryRecord task(String id, String text, String status, Instant at) {
    return MemoryRecord.create(
        id,
        SCOPE,
        AgentTypes.TASK,
        text,
        Map.of("authority", "HUMAN", "taskId", "rotate", TaskGraph.PROGRESS_KEY, status),
        at);
  }

  private void admit(MemoryRecord record) {
    store.admit(
        record,
        new float[] {1, 0, 0},
        AdmissionSettings.defaults(),
        MemoryGovernor.none(),
        record.validity().recordedAt(),
        MemoryStore.CandidateAccess.system("test"));
  }

  private void supersede(String id, MemoryRecord replacement) {
    store.supersede(
        SCOPE,
        id,
        store.get(SCOPE, id).orElseThrow().contentHash(),
        replacement,
        new float[] {0, 1, 0},
        AdmissionSettings.defaults(),
        MemoryGovernor.none(),
        T1,
        "jordan",
        MemoryStore.CandidateAccess.system("test"));
  }

  @Test
  void anAdmissionSettingAStatusTheBoardCannotReadIsRefusedAndWritesNothing() {
    assertThatThrownBy(() -> admit(task("t1", "Rotate the key.", "deprecated", T0)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("open, in-progress or done");
    assertThat(store.get(SCOPE, "t1")).isEmpty();
    admit(task("t2", "Rotate the key.", "in-progress", T0));
    assertThat(store.get(SCOPE, "t2")).isPresent();
  }

  /**
   * Review of #643: an unchanged status is exempt only on a real replacement of a task. Naming a
   * semantic note with the same status under {@code supersedes}, or superseding such a note with a
   * task, does not exempt the task's unreadable status.
   */
  @Test
  void anotherTypesStatusOrASupersedesMarkerExemptsNothing() {
    admit(
        MemoryRecord.create(
            "note",
            SCOPE,
            "semantic",
            "The rotation runbook is a draft.",
            Map.of("authority", "HUMAN", TaskGraph.PROGRESS_KEY, "draft"),
            T0));
    var marked =
        MemoryRecord.create(
            "t-marked",
            SCOPE,
            AgentTypes.TASK,
            "Rotate the key.",
            Map.of(
                "authority",
                "HUMAN",
                "taskId",
                "rotate",
                TaskGraph.PROGRESS_KEY,
                "draft",
                "supersedes",
                "note"),
            T0);
    assertThatThrownBy(() -> admit(marked)).isInstanceOf(IllegalArgumentException.class);
    assertThat(store.get(SCOPE, "t-marked")).isEmpty();

    assertThatThrownBy(() -> supersede("note", task("t-over", "Rotate the key.", "draft", T1)))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(store.get(SCOPE, "note").orElseThrow().validity().isOpenValidity()).isTrue();
    assertThat(store.get(SCOPE, "t-over")).isEmpty();
  }

  @Test
  void anUpdateThatLeavesALegacyStatusAloneIsNotRefused() {
    // Stored before the check, through the engine's direct write (which bypasses admission).
    store.remember(task("legacy", "Rotate the key.", "banana", T0), new float[] {1, 0, 0});

    supersede("legacy", task("legacy-2", "Rotate the signing key.", "banana", T1));
    assertThat(store.get(SCOPE, "legacy-2")).isPresent();

    // Setting it to another unreadable value is refused, and the current version stays current.
    assertThatThrownBy(
            () -> supersede("legacy-2", task("legacy-3", "Rotate it now.", "deprecated", T1)))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(store.get(SCOPE, "legacy-2").orElseThrow().validity().isOpenValidity()).isTrue();
    assertThat(store.get(SCOPE, "legacy-3")).isEmpty();
  }
}
