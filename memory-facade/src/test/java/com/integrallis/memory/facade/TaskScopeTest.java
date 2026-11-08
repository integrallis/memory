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
package com.integrallis.memory.facade;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

import com.integrallis.memory.api.admission.AdmissionJournal;
import com.integrallis.memory.api.admission.AdmissionJournal.Outcome;
import com.integrallis.memory.api.admission.WritePolicies;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.review.ReviewItem;
import com.integrallis.memory.api.security.IsolationPolicy;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.security.SecuredMemoryStore;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * #292: a task scope over the session staging path. A task's notes are staged, never written to
 * long-term memory, until the task settles; success promotes them through the ordinary promotion
 * path (admission, the write policy, the review queue), failure and abandonment discard them
 * through #294's chokepoint, and every settlement is one {@code TASK_SETTLED} journal line beside
 * the lines each note wrote on its own path.
 *
 * <p>What isolation this gives, stated as the tests check it: staged notes live in the task's own
 * working-memory session, so no recall, by anyone, returns them before promotion; a sibling task's
 * context cannot contain them. After promotion they are ordinary long-term memories, and since
 * sessions and agents are filters within a segment rather than partitions (MemoryScope), every
 * reader of the segment sees them.
 */
class TaskScopeTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final Principal SELF = Principal.user("jordan", "acme");

  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var vector = new float[4];
          vector[Math.floorMod(text.hashCode(), 4)] = 1;
          return vector;
        }

        @Override
        public int dimension() {
          return 4;
        }
      };

  private final List<AdmissionJournal.Entry> lines =
      Collections.synchronizedList(new ArrayList<>());
  private Memory memory;

  @BeforeEach
  void setUp() {
    memory = newMemory(false);
  }

  private Memory newMemory(boolean gate) {
    var built = Memory.builder().embedder(EMBEDDER).taskOutcomeGate(gate).build();
    built.engine().admissionJournal(AdmissionJournal.inMemory(lines));
    return built;
  }

  @AfterEach
  void tearDown() {
    memory.close();
  }

  private List<String> longTermContents() {
    return memory.engine().records(JORDAN).stream().map(MemoryRecord::content).toList();
  }

  private List<AdmissionJournal.Entry> linesFor(String recordId) {
    return lines.stream().filter(l -> l.recordId().equals(recordId)).toList();
  }

  private AdmissionJournal.Entry settledLine(String taskId) {
    var settled =
        lines.stream()
            .filter(l -> l.outcome() == Outcome.TASK_SETTLED)
            .filter(l -> l.otherId().filter(taskId::equals).isPresent())
            .toList();
    assertThat(settled).as("one TASK_SETTLED line for %s in %s", taskId, lines).hasSize(1);
    return settled.getFirst();
  }

  // --- the error path ------------------------------------------------------------------------

  @Test
  void aTaskWhoseBodyThrowsDiscardsItsNotesAndJournalsWhy() {
    TaskScope opened = null;
    MemoryRecord noted = null;
    try (var task = memory.openTask(SELF, JORDAN, TaskOptions.defaults())) {
      opened = task;
      noted = task.note("The flaky test is in PaymentsIT.");
      throw new IllegalStateException("the agent crashed");
    } catch (IllegalStateException expected) {
      assertThat(expected).hasMessage("the agent crashed");
    }

    var result = opened.result().orElseThrow();
    assertThat(result.outcome()).isEqualTo(TaskOutcome.ABANDONED);
    assertThat(result.settlement()).isEqualTo(TaskResult.Settlement.DISCARDED);
    assertThat(result.staged()).isEqualTo(1);
    assertThat(result.discarded()).isEqualTo(1);
    assertThat(result.promoted()).isZero();
    // Long-term memory is unchanged.
    assertThat(longTermContents()).isEmpty();
    // The note's own RETIRED line, through #294's chokepoint, and the task's line tying it in.
    assertThat(linesFor(noted.id()))
        .singleElement()
        .satisfies(
            line -> {
              assertThat(line.outcome()).isEqualTo(Outcome.RETIRED);
              assertThat(line.detail())
                  .contains("session " + opened.id())
                  .contains("closed without an outcome");
            });
    assertThat(settledLine(opened.id()).detail())
        .contains("closed without an outcome")
        .contains("discarded 1");
    assertThat(memory.sessionDiscards().stagedAbandoned()).isEqualTo(1);
    // The task's session is gone, not left to expire.
    assertThat(memory.session(SELF, opened.scope())).isEmpty();
  }

  @Test
  void aFailedTaskDiscardsItsNotesUnderItsReason() {
    var task = memory.openTask(SELF, JORDAN, TaskOptions.defaults());
    var noted = task.note("Retrying the deploy fixes it.");
    task.fail("tests red after the change");
    task.close();

    var result = task.result().orElseThrow();
    assertThat(result.outcome()).isEqualTo(TaskOutcome.FAILED);
    assertThat(result.settlement()).isEqualTo(TaskResult.Settlement.DISCARDED);
    assertThat(result.reason()).contains("tests red after the change");
    assertThat(longTermContents()).isEmpty();
    assertThat(linesFor(noted.id()))
        .singleElement()
        .satisfies(line -> assertThat(line.detail()).contains("tests red after the change"));
    assertThat(memory.sessionDiscards().stagedFailed()).isEqualTo(1);
  }

  // --- success -------------------------------------------------------------------------------

  @Test
  void aSuccessWithVerifierEvidencePromotesThroughAdmissionAndTheCountsMatchTheJournal() {
    var task = memory.openTask(SELF, JORDAN, TaskOptions.defaults());
    var first = task.note("The build needs JDK 25.");
    var second = task.note("Integration tests need Docker.");
    var repeat = task.note("The build needs JDK 25.");
    task.succeed(
        TaskEvidence.by(WriteAuthority.VERIFIER)
            .withCommand("./gradlew test", 0)
            .withReportHash("sha256:abc"));
    task.close();

    var result = task.result().orElseThrow();
    assertThat(result.outcome()).isEqualTo(TaskOutcome.SUCCEEDED);
    assertThat(result.settlement()).isEqualTo(TaskResult.Settlement.PROMOTED);
    assertThat(result.staged()).isEqualTo(3);
    assertThat(result.promoted()).isEqualTo(2);
    assertThat(result.duplicates()).isEqualTo(1);
    assertThat(result.authority()).contains(WriteAuthority.VERIFIER);
    assertThat(longTermContents())
        .containsExactlyInAnyOrder("The build needs JDK 25.", "Integration tests need Docker.");
    assertThat(memory.engine().get(JORDAN, first.id()).orElseThrow().metadata())
        .containsEntry(WriteAuthority.KEY, "VERIFIER");
    // Each note went through admission and wrote its own line; the counts are those lines.
    assertThat(linesFor(first.id()))
        .extracting(AdmissionJournal.Entry::outcome)
        .containsExactly(Outcome.ADMITTED);
    assertThat(linesFor(second.id()))
        .extracting(AdmissionJournal.Entry::outcome)
        .containsExactly(Outcome.ADMITTED);
    assertThat(linesFor(repeat.id()))
        .extracting(AdmissionJournal.Entry::outcome)
        .containsExactly(Outcome.EXACT_DUPLICATE);
    var settled = settledLine(task.id());
    assertThat(settled.authority()).contains(WriteAuthority.VERIFIER);
    assertThat(settled.detail())
        .contains("promoted 2 of 3")
        .contains("./gradlew test")
        .contains("exit 0")
        .contains("sha256:abc");
    assertThat(memory.session(SELF, task.scope())).isEmpty();
  }

  @Test
  void anUnsettledTaskMayBeToldToPromoteAsTheAgent() {
    var task =
        memory.openTask(
            SELF,
            JORDAN,
            TaskOptions.defaults().withOnUnsettled(TaskOptions.OnUnsettled.PROMOTE));
    var noted = task.note("Use the staging bucket for fixtures.");
    task.close();

    var result = task.result().orElseThrow();
    assertThat(result.outcome()).isEqualTo(TaskOutcome.ABANDONED);
    assertThat(result.settlement()).isEqualTo(TaskResult.Settlement.PROMOTED);
    assertThat(memory.engine().get(JORDAN, noted.id()).orElseThrow().metadata())
        .containsEntry(WriteAuthority.KEY, "AGENT");
  }

  @Test
  void theResultReportsWhatThePolicyRefusedAndWhatWasQueuedForReview() {
    memory.engine().writePolicies(WritePolicies.parse("HUMAN,AGENT", "HUMAN", ""));
    memory.engine().reviewQueue(true);
    memory.remember(
        SELF,
        MemoryRecord.create(
            "old",
            JORDAN,
            MemoryType.SEMANTIC.id(),
            "The build tool is Maven.",
            Map.of(
                "subject", "build", "predicate", "tool", WriteAuthority.KEY, "HUMAN"),
            java.time.Instant.now()));

    var refusedTask = memory.openTask(SELF, JORDAN, TaskOptions.defaults());
    refusedTask.note("Refused for its authority.");
    refusedTask.succeed(TaskEvidence.by(WriteAuthority.VERIFIER));
    refusedTask.close();
    assertThat(refusedTask.result().orElseThrow().refused()).isEqualTo(1);
    assertThat(refusedTask.result().orElseThrow().promoted()).isZero();

    var queuedTask = memory.openTask(SELF, JORDAN, TaskOptions.defaults());
    queuedTask.note(
        MemoryRecord.create(
            "n-gradle",
            JORDAN,
            MemoryType.SEMANTIC.id(),
            "The build tool is Gradle.",
            Map.of("subject", "build", "predicate", "tool"),
            java.time.Instant.now()));
    queuedTask.succeed();
    queuedTask.close();
    var queued = queuedTask.result().orElseThrow();
    assertThat(queued.leftStanding()).isEqualTo(1);
    assertThat(queued.queuedForReview()).isEqualTo(1);
    assertThat(memory.engine().reviewItems(JORDAN, ReviewItem.Status.OPEN)).hasSize(1);
    assertThat(settledLine(queuedTask.id()).detail()).contains("1 queued for review");
  }

  // --- isolation -----------------------------------------------------------------------------

  @Test
  void stagedNotesAreInvisibleToEveryRecallAndToASiblingTasksContextUntilPromoted() {
    var task = memory.openTask(SELF, JORDAN, TaskOptions.defaults());
    task.note("Staging secret: the cache key is per tenant.");

    assertThat(memory.recall(SELF, JORDAN, "cache key tenant", 10)).isEmpty();
    var sibling =
        memory.openTask(SELF, JORDAN, TaskOptions.defaults().withContext("cache key tenant", 10));
    assertThat(sibling.context()).isEmpty();

    task.succeed();
    task.close();

    // After promotion it is an ordinary memory of the segment: a filter, not a partition.
    assertThat(memory.recall(SELF, JORDAN, "cache key tenant", 10))
        .extracting(MemoryRecord::content)
        .contains("Staging secret: the cache key is per tenant.");
    // The sibling's context was computed once, at open, and does not move.
    assertThat(sibling.context()).isEmpty();
    sibling.close();
  }

  @Test
  void theContextIsRecalledOnceAtOpenAndAResumedHandleSeesTheSameMemories() {
    memory.remember(
        SELF,
        MemoryRecord.create(
            "known",
            JORDAN,
            MemoryType.SEMANTIC.id(),
            "Deploys go through the release train.",
            Map.of(WriteAuthority.KEY, "HUMAN"),
            java.time.Instant.now()));
    var task =
        memory.openTask(SELF, JORDAN, TaskOptions.defaults().withContext("release train", 5));
    assertThat(task.context()).extracting(MemoryRecord::id).containsExactly("known");

    memory.remember(
        SELF,
        MemoryRecord.create(
            "later",
            JORDAN,
            MemoryType.SEMANTIC.id(),
            "The release train leaves on Thursdays.",
            Map.of(WriteAuthority.KEY, "HUMAN"),
            java.time.Instant.now()));

    assertThat(task.context()).extracting(MemoryRecord::id).containsExactly("known");
    var resumed = memory.task(SELF, JORDAN, task.id()).orElseThrow();
    assertThat(resumed.context()).extracting(MemoryRecord::id).containsExactly("known");
    task.close();
  }

  @Test
  void anotherAgentCannotResumeOrNoteIntoAnAgentsTaskUnderAgentPrivacy() {
    var planner = Principal.agent("planner", "acme", "jordan");
    var coder = Principal.agent("coder", "acme", "jordan");
    var task = memory.openTask(planner, JORDAN.withAgent("planner"), TaskOptions.defaults());
    memory.secured().isolation(new IsolationPolicy(false, false, true, List.of()));

    assertThatExceptionOfType(SecuredMemoryStore.AccessDeniedException.class)
        .isThrownBy(() -> memory.task(coder, JORDAN.withAgent("planner"), task.id()));
    assertThat(memory.task(planner, JORDAN.withAgent("planner"), task.id())).isPresent();
    task.close();
  }

  // --- nesting -------------------------------------------------------------------------------

  @Test
  void aChildsNotesStayOutOfLongTermMemoryUntilTheParentSucceeds() {
    var parent = memory.openTask(SELF, JORDAN, TaskOptions.defaults());
    parent.note("Parent: the API is versioned.");
    try (var child = parent.child()) {
      child.note("Child: v2 routes live under /api/v2.");
      child.succeed();
    }
    assertThat(longTermContents()).isEmpty();
    assertThat(memory.session(SELF, parent.scope()).orElseThrow().staged())
        .extracting(MemoryRecord::content)
        .containsExactly("Parent: the API is versioned.", "Child: v2 routes live under /api/v2.");

    parent.succeed();
    parent.close();

    assertThat(longTermContents())
        .containsExactlyInAnyOrder(
            "Parent: the API is versioned.", "Child: v2 routes live under /api/v2.");
    var result = parent.result().orElseThrow();
    assertThat(result.promoted()).isEqualTo(2);
  }

  @Test
  void aChildThatSucceededIsMergedAndJournalledAsSuch() {
    var parent = memory.openTask(SELF, JORDAN, TaskOptions.defaults());
    var child = parent.child();
    child.note("Child note.");
    child.succeed();
    child.close();

    var result = child.result().orElseThrow();
    assertThat(result.settlement()).isEqualTo(TaskResult.Settlement.MERGED_INTO_PARENT);
    assertThat(result.merged()).isEqualTo(1);
    assertThat(result.parentTaskId()).contains(parent.id());
    assertThat(settledLine(child.id()).detail()).contains("merged 1").contains(parent.id());
    parent.close();
  }

  @Test
  void aFailingParentDiscardsItsChildrensNotesMergedOrStillOpen() {
    var parent = memory.openTask(SELF, JORDAN, TaskOptions.defaults());
    var merged = parent.child();
    merged.note("Merged child note.");
    merged.succeed();
    merged.close();
    var open = parent.child();
    open.note("Open child note.");

    parent.fail("the change was reverted");
    parent.close();

    assertThat(longTermContents()).isEmpty();
    // LIFO: the open child settled first, by its own rule (discard), then the parent.
    assertThat(open.result().orElseThrow().settlement())
        .isEqualTo(TaskResult.Settlement.DISCARDED);
    assertThat(open.result().orElseThrow().outcome()).isEqualTo(TaskOutcome.ABANDONED);
    assertThat(parent.result().orElseThrow().discarded()).isEqualTo(1);
    var settledOrder =
        lines.stream()
            .filter(l -> l.outcome() == Outcome.TASK_SETTLED)
            .map(l -> l.otherId().orElseThrow())
            .toList();
    assertThat(settledOrder).containsExactly(merged.id(), open.id(), parent.id());
  }

  @Test
  void anOpenChildWhoseOutcomeWasReportedIsSettledByItBeforeTheParent() {
    var parent = memory.openTask(SELF, JORDAN, TaskOptions.defaults());
    var child = parent.child();
    child.note("Reported but not closed.");
    child.succeed();

    parent.succeed();
    parent.close();

    assertThat(child.result().orElseThrow().settlement())
        .isEqualTo(TaskResult.Settlement.MERGED_INTO_PARENT);
    assertThat(longTermContents()).containsExactly("Reported but not closed.");
  }

  @Test
  void aChildCannotBeOpenedOrNotedIntoOnceItsParentHasSettled() {
    var parent = memory.openTask(SELF, JORDAN, TaskOptions.defaults());
    var child = parent.child();
    parent.close();

    assertThatIllegalStateException().isThrownBy(parent::child);
    assertThatIllegalStateException().isThrownBy(() -> child.note("too late"));
    assertThat(child.result().orElseThrow().settlement())
        .isEqualTo(TaskResult.Settlement.DISCARDED);
  }

  // --- the outcome gate ----------------------------------------------------------------------

  @Test
  void theOutcomeGateIsOffByDefaultAndAnAgentsSuccessPromotes() {
    assertThat(memory.taskOutcomeGate()).isFalse();
    var task = memory.openTask(SELF, JORDAN, TaskOptions.defaults());
    task.note("Agent-reported success.");
    task.succeed();
    task.close();

    assertThat(task.result().orElseThrow().outcomeGate()).isFalse();
    assertThat(task.result().orElseThrow().settlement())
        .isEqualTo(TaskResult.Settlement.PROMOTED);
    assertThat(longTermContents()).containsExactly("Agent-reported success.");
  }

  @Test
  void withTheGateOnOnlyAVerifierOrHookSuccessPromotes() {
    memory.close();
    memory = newMemory(true);
    assertThat(memory.taskOutcomeGate()).isTrue();

    var agent = memory.openTask(SELF, JORDAN, TaskOptions.defaults());
    var refused = agent.note("Self-certified.");
    agent.succeed();
    agent.close();
    var agentResult = agent.result().orElseThrow();
    assertThat(agentResult.outcomeGate()).isTrue();
    assertThat(agentResult.gateRefused()).isTrue();
    assertThat(agentResult.settlement()).isEqualTo(TaskResult.Settlement.DISCARDED);
    assertThat(longTermContents()).isEmpty();
    assertThat(memory.sessionDiscards().stagedUnverified()).isEqualTo(1);
    assertThat(linesFor(refused.id()))
        .singleElement()
        .satisfies(line -> assertThat(line.detail()).contains("outcome gate"));

    var hook = memory.openTask(SELF, JORDAN, TaskOptions.defaults());
    hook.note("Verified by the harness.");
    hook.succeed(TaskEvidence.by(WriteAuthority.HOOK).withCommand("pytest", 0));
    hook.close();
    assertThat(hook.result().orElseThrow().gateRefused()).isFalse();
    assertThat(longTermContents()).containsExactly("Verified by the harness.");

    var unsettled =
        memory.openTask(
            SELF,
            JORDAN,
            TaskOptions.defaults().withOnUnsettled(TaskOptions.OnUnsettled.PROMOTE));
    unsettled.note("Never verified.");
    unsettled.close();
    assertThat(unsettled.result().orElseThrow().gateRefused()).isTrue();
    assertThat(longTermContents()).containsExactly("Verified by the harness.");
  }

  // --- the handle ----------------------------------------------------------------------------

  @Test
  void anOutcomeIsReportedOnceAndNothingIsNotedAfterIt() {
    var task = memory.openTask(SELF, JORDAN, TaskOptions.defaults());
    task.succeed();
    assertThatIllegalStateException().isThrownBy(() -> task.fail("changed my mind"));
    assertThatIllegalStateException().isThrownBy(() -> task.note("after the outcome"));
    task.close();
    task.close();
    assertThat(lines.stream().filter(l -> l.outcome() == Outcome.TASK_SETTLED)).hasSize(1);
  }

  @Test
  void aResumedHandleSettlesTheSameTask() {
    var task = memory.openTask(SELF, JORDAN, TaskOptions.defaults());
    var resumed = memory.task(SELF, JORDAN, task.id()).orElseThrow();
    resumed.note("Noted through another handle.");
    resumed.succeed();
    resumed.close();

    assertThat(longTermContents()).containsExactly("Noted through another handle.");
    assertThat(memory.task(SELF, JORDAN, task.id())).isEmpty();
    // The first handle finds the task already settled elsewhere and says so.
    task.close();
    assertThat(task.result().orElseThrow().settlement())
        .isEqualTo(TaskResult.Settlement.NOT_LIVE);
  }

  @Test
  void aPlainSessionIsNotATask() {
    memory.append(
        SELF,
        JORDAN.withSession("chat-1"),
        com.integrallis.memory.api.model.MemoryMessage.user("hi", java.time.Instant.now()));
    assertThat(memory.task(SELF, JORDAN, "chat-1")).isEmpty();
  }
}
