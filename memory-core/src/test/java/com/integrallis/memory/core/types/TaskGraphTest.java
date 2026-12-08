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
package com.integrallis.memory.core.types;

import static com.integrallis.memory.core.types.AgentTypesFixture.SCOPE;
import static com.integrallis.memory.core.types.AgentTypesFixture.admit;
import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.temporal.InvalidationClaim;
import com.integrallis.memory.api.temporal.InvalidationReason;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.core.projection.Projection;
import com.integrallis.memory.core.projection.ProjectionWriteBack;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * #40: task records carry dependency edges, and {@link TaskGraph#ready()} returns the DAG frontier
 * — open tasks whose every blocker is done — and nothing else.
 */
class TaskGraphTest {

  private static final Instant T0 = Instant.parse("2026-05-01T09:00:00Z");
  private static final Instant LATER = Instant.parse("2026-05-02T09:00:00Z");
  private static final Instant NOW = Instant.parse("2026-05-03T09:00:00Z");

  private MemoryStore store;

  @BeforeEach
  void setUp() {
    store = AgentTypesFixture.store();
  }

  @AfterEach
  void tearDown() {
    store.close();
  }

  private MemoryRecord task(String id, String title, String... pairs) {
    var metadata = new HashMap<String, String>();
    for (var i = 0; i < pairs.length; i += 2) {
      metadata.put(pairs[i], pairs[i + 1]);
    }
    return admit(store, id, AgentTypes.TASK, title, metadata, T0);
  }

  /** The fixture: every shape the frontier has to get right, in one segment. */
  private void seedFixture() {
    task("t-1", "Set up CI");
    task("t-2", "Write the integration tests", "blockedBy", "t-1");
    task("t-3", "Fix the lint warnings", "progress", "done");
    task("t-4", "Cut the release branch", "progress", "open", "blockedBy", "t-3");
    task("t-5", "Publish the release", "blockedBy", "t-2, t-3");
    task("t-6", "Refactor the parser", "progress", "in-progress");
    task("t-7", "Migrate the schema", "blockedBy", "t-8");
    task("t-8", "Backfill the column", "blockedBy", "t-7");
    task("t-9", "Wire the dashboard", "blockedBy", "t-404");
    task("t-10", "Announce the release");
    task("t-11", "Draft the announcement", "blocks", "t-10");
    task("t-12", "Abandoned spike");
    store.invalidate(
        SCOPE, "t-12", InvalidationClaim.of(LATER, InvalidationReason.RETRACTED, "riley", LATER));
    // Not a task: a status key on another type must not put it on the board.
    admit(store, "note-1", "semantic", "The CI runner is slow.", Map.of("progress", "open"), T0);
  }

  @Test
  void readyIsTheFrontierOfTheFixtureAndNothingElse() {
    seedFixture();

    var graph = TaskGraph.of(store.records(SCOPE), NOW);

    assertThat(graph.ready())
        .extracting(TaskGraph.Task::taskId)
        .containsExactly("t-1", "t-11", "t-4");
  }

  @Test
  void blockersAreReportedPerTaskInBothDirections() {
    seedFixture();

    var graph = TaskGraph.of(store.records(SCOPE), NOW);

    assertThat(graph.openBlockersOf("t-2")).containsExactly("t-1");
    assertThat(graph.openBlockersOf("t-5")).containsExactly("t-2");
    assertThat(graph.openBlockersOf("t-4")).isEmpty();
    // `blocks` on t-11 is the same edge as `blockedBy` on t-10.
    assertThat(graph.openBlockersOf("t-10")).containsExactly("t-11");
    assertThat(graph.openBlockersOf("t-9")).containsExactly("t-404");
  }

  @Test
  @Timeout(5)
  void aCycleTerminatesIsNeverReadyAndIsReported() {
    seedFixture();

    var graph = TaskGraph.of(store.records(SCOPE), NOW);

    assertThat(graph.ready()).extracting(TaskGraph.Task::taskId).doesNotContain("t-7", "t-8");
    assertThat(graph.problems())
        .anySatisfy(p -> assertThat(p.reason()).contains("cycle").contains("t-7").contains("t-8"));
  }

  @Test
  void aSelfBlockingTaskIsACycleOfOne() {
    task("t-1", "Chase my own tail", "blockedBy", "t-1");

    var graph = TaskGraph.of(store.records(SCOPE), NOW);

    assertThat(graph.ready()).isEmpty();
    assertThat(graph.problems()).anySatisfy(p -> assertThat(p.reason()).contains("cycle"));
  }

  @Test
  void aDanglingBlockerBlocksAndIsReported() {
    seedFixture();

    var graph = TaskGraph.of(store.records(SCOPE), NOW);

    assertThat(graph.problems())
        .anySatisfy(
            p -> {
              assertThat(p.recordId()).isEqualTo("t-9");
              assertThat(p.reason()).contains("t-404");
            });
  }

  @Test
  void aRetiredTaskIsNotOnTheBoardButWasAsOfBeforeItsRetirement() {
    seedFixture();

    assertThat(TaskGraph.of(store.records(SCOPE), NOW).task("t-12")).isEmpty();
    assertThat(TaskGraph.of(store.records(SCOPE), T0).task("t-12")).isPresent();
  }

  @Test
  void finishingABlockerBySupersessionReleasesItsDependentAndKeepsHistory() {
    task("t-1", "Set up CI", "taskId", "ci");
    task("t-2", "Write the integration tests", "taskId", "tests", "blockedBy", "ci");
    var before = store.get(SCOPE, "t-1").orElseThrow();
    var done =
        MemoryRecord.create(
            "t-1-done",
            SCOPE,
            AgentTypes.TASK,
            "Set up CI",
            Map.of("taskId", "ci", "progress", "done"),
            LATER);
    store.supersede(
        SCOPE,
        "t-1",
        before.contentHash(),
        done,
        AgentTypesFixture.vector("t-1-done"),
        AdmissionSettings.defaults(),
        d -> {},
        LATER,
        "riley",
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));

    assertThat(TaskGraph.of(store.records(SCOPE), NOW).ready())
        .extracting(TaskGraph.Task::taskId)
        .containsExactly("tests");
    // As of before the change, the frontier was CI itself.
    assertThat(TaskGraph.of(store.records(SCOPE), T0).ready())
        .extracting(TaskGraph.Task::taskId)
        .containsExactly("ci");
  }

  @Test
  void anUnknownStatusIsReportedAndCountsAsUnfinished() {
    // Admission refuses a status the board cannot read (#614), so this is a task stored before
    // that rule, planted through the engine's direct write, which bypasses admission.
    store.remember(
        com.integrallis.memory.api.model.MemoryRecord.create(
            "t-1", SCOPE, AgentTypes.TASK, "Set up CI", Map.of("status", "blocked"), T0),
        AgentTypesFixture.vector("t-1"));
    task("t-2", "Write the integration tests", "blockedBy", "t-1");

    var graph = TaskGraph.of(store.records(SCOPE), NOW);

    assertThat(graph.ready()).isEmpty();
    assertThat(graph.task("t-1")).isEmpty();
    assertThat(graph.problems())
        .anySatisfy(
            p -> {
              assertThat(p.recordId()).isEqualTo("t-1");
              assertThat(p.reason()).contains("blocked").contains("open, in-progress, done");
            });
  }

  @Test
  void twoCurrentRecordsForOneTaskAreAConflictNotAChoice() {
    task("t-1", "Set up CI", "taskId", "ci");
    task("t-1b", "Set up CI on the new runner", "taskId", "ci", "progress", "done");
    task("t-2", "Write the integration tests", "blockedBy", "ci");

    var graph = TaskGraph.of(store.records(SCOPE), NOW);

    assertThat(graph.ready()).isEmpty();
    assertThat(graph.openBlockersOf("t-2")).containsExactly("ci");
    assertThat(graph.problems())
        .anySatisfy(p -> assertThat(p.reason()).contains("ci").contains("t-1").contains("t-1b"));
  }

  @Test
  void aStatusChangeMadeInTheProjectionReleasesTheDependent(@TempDir Path dir) throws IOException {
    // Created the way an agent's file would be: no taskId, so the task is known by its id, and
    // the write path's new reading (id--<digest>) must still be the same task.
    task("t-1", "Set up CI", "progress", "open");
    task("t-2", "Write the integration tests", "blockedBy", "t-1");
    Projection.render(store, SCOPE, dir);
    var file = dir.resolve("t-1.md");
    var text = Files.readString(file);
    assertThat(text).contains("\"progress\": \"open\"");
    Files.writeString(file, text.replace("\"progress\": \"open\"", "\"progress\": \"done\""));

    var report =
        ProjectionWriteBack.apply(
            store,
            SCOPE,
            dir,
            AgentTypesFixture::vector,
            AdmissionSettings.defaults(),
            NOW.plus(Duration.ofHours(1)),
            com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                "test: writes the engine directly"));

    assertThat(report.of(ProjectionWriteBack.Kind.SUPERSEDED)).hasSize(1);
    var graph = TaskGraph.of(store.records(SCOPE), NOW.plus(Duration.ofHours(2)));
    assertThat(graph.ready()).extracting(TaskGraph.Task::taskId).containsExactly("t-2");
    assertThat(graph.task("t-1").orElseThrow().status()).isEqualTo(TaskGraph.Status.DONE);
    assertThat(graph.task("t-1").orElseThrow().record().id()).startsWith("t-1--");
    assertThat(graph.problems()).isEmpty();
  }

  @Test
  @Timeout(10)
  void aTenThousandTaskChainHasAFrontierOfOne() {
    // ScaleTest's rule: a board is not four records. A chain is the worst case for anything that
    // walks dependencies, and a single cycle-free pass must stay linear in it.
    var records = new ArrayList<MemoryRecord>();
    for (var i = 0; i < 10_000; i++) {
      var metadata = i == 0 ? Map.<String, String>of() : Map.of("blockedBy", "c-" + (i - 1));
      records.add(MemoryRecord.create("c-" + i, SCOPE, AgentTypes.TASK, "step " + i, metadata, T0));
    }

    var graph = TaskGraph.of(records, NOW);

    assertThat(graph.ready()).extracting(TaskGraph.Task::taskId).containsExactly("c-0");
    assertThat(graph.problems()).isEmpty();
  }
}
