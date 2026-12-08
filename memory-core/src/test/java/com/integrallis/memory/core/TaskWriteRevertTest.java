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

import com.integrallis.memory.api.admission.AdmissionJournal;
import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.WritePolicies;
import com.integrallis.memory.api.admission.WritePolicy;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.api.review.ReviewItem;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * #293, experiment X3 (deterministic, no model): a compensating revert of one task's direct writes.
 * The task is named by its writer (the scope's agent, and its session when the scope names one) and
 * the time it started. A dry run lists what would happen and writes nothing; applying it, bound to
 * the dry run's fingerprint, retires every record the task wrote and reinstates, as a new version,
 * each belief a task write superseded. A belief that something other than the task has superseded
 * since is not reinstated silently: a held version goes to a review item. Journalled line for line;
 * reverting twice reverts nothing.
 */
class TaskWriteRevertTest {

  private static final MemoryScope USER = MemoryScope.of("acme", "jordan");
  private static final MemoryScope CODER = USER.withAgent("coder");
  private static final Instant T0 = Instant.parse("2026-03-02T00:00:00Z");
  private static final Instant T1 = Instant.parse("2026-03-03T00:00:00Z");
  private static final Instant T1B = Instant.parse("2026-03-03T12:00:00Z");
  private static final Instant T2 = Instant.parse("2026-03-04T00:00:00Z");

  private MemoryStore store;
  private final List<AdmissionJournal.Entry> lines = new ArrayList<>();

  @BeforeEach
  void setUp() {
    store =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(4),
            new Bm25TextIndex(),
            RetrievalSettings.defaults());
    store.admissionJournal(AdmissionJournal.inMemory(lines));
  }

  @AfterEach
  void tearDown() {
    store.close();
  }

  private static MemoryRecord command(MemoryScope by, String id, String value, Instant at) {
    return MemoryRecord.create(
        id,
        by,
        MemoryType.SEMANTIC,
        value,
        Map.of(
            "subject",
            "build",
            "predicate",
            "command",
            "cardinality",
            "one",
            WriteAuthority.KEY,
            "HUMAN"),
        at);
  }

  private void admit(MemoryRecord record, float[] vector, Instant at) {
    store.admit(
        record,
        vector,
        AdmissionSettings.defaults(),
        d -> {},
        at,
        MemoryStore.CandidateAccess.system("test: writes the engine directly"));
  }

  private TaskRevertPlan plan(MemoryScope writer, Instant since) {
    return store.planTaskRevert(writer, since, null, MemoryStore.CandidateAccess.system("test"));
  }

  private TaskRevertPlan.Outcome apply(
      MemoryScope writer,
      Instant since,
      String fingerprint,
      String by,
      WriteAuthority authority,
      Instant now) {
    return store.applyTaskRevert(
        writer,
        since,
        null,
        fingerprint,
        by,
        authority,
        com.integrallis.memory.api.admission.AdmissionSettings.defaults(),
        now,
        MemoryStore.CandidateAccess.system("test"));
  }

  private TaskRevertPlan.Outcome revert(MemoryScope writer, Instant since, Instant now) {
    return apply(
        writer, since, plan(writer, since).fingerprint(), "jordan", WriteAuthority.HUMAN, now);
  }

  private List<String> validAt(Instant eventTime, Instant knownAt) {
    return store.history(USER, "build", "command").stream()
        .filter(r -> r.validity().wasKnownAt(knownAt))
        .filter(r -> r.validity().isValidAt(eventTime, knownAt))
        .map(MemoryRecord::content)
        .toList();
  }

  private List<MemoryRecord> currentCommands() {
    return store.history(USER, "build", "command").stream()
        .filter(r -> r.validity().isOpenValidity() && r.validity().isCurrentRecord())
        // a version held for review is stored, not believed: it is not recalled until decided
        .filter(r -> !"pending".equals(r.metadata().get(MemoryStore.REVIEW_KEY)))
        .toList();
  }

  /** X3: admit A; the task writes B superseding A, and C new; revert the task. */
  private void scriptedTask() {
    admit(command(CODER, "A", "./gradlew build", T0), new float[] {1, 0, 0, 0}, T0);
    admit(command(CODER, "B", "make all", T1), new float[] {0, 1, 0, 0}, T1);
    admit(
        MemoryRecord.create(
            "C",
            CODER,
            MemoryType.SEMANTIC,
            "CI runs on Fridays.",
            Map.of(WriteAuthority.KEY, "HUMAN"),
            T1),
        new float[] {0, 0, 1, 0},
        T1);
  }

  @Test
  void theDryRunListsTheTasksWritesAndTheBeliefToReinstateAndWritesNothing() {
    scriptedTask();
    var size = store.size();
    var journalled = lines.size();

    var plan = plan(CODER, T1);

    assertThat(plan.retire()).containsExactly("B", "C");
    assertThat(plan.reinstate()).containsExactly(new TaskRevertPlan.Reinstatement("A", "B"));
    assertThat(plan.review()).isEmpty();
    assertThat(plan.isEmpty()).isFalse();
    assertThat(plan.render()).contains("B").contains("C").contains("A");
    assertThat(store.size()).as("a dry run writes nothing").isEqualTo(size);
    assertThat(lines).as("a dry run journals nothing").hasSize(journalled);
    assertThat(currentCommands()).extracting(MemoryRecord::id).containsExactly("B");
  }

  @Test
  void applyingRetiresTheTasksWritesAndReinstatesTheBeliefItSupersededAsANewVersion() {
    scriptedTask();
    var plan = plan(CODER, T1);

    var outcome = apply(CODER, T1, plan.fingerprint(), "jordan", WriteAuthority.HUMAN, T2);

    assertThat(outcome.retired()).containsExactly("B", "C");
    assertThat(outcome.reinstated())
        .extracting(TaskRevertPlan.Restored::incumbentId)
        .containsExactly("A");
    var restoredId = outcome.reinstated().getFirst().restoredId();
    assertThat(restoredId).isNotEqualTo("A");

    // zero current records recorded by the task after T1
    for (var id : List.of("B", "C")) {
      var written = store.get(USER, id).orElseThrow();
      assertThat(written.validity().isValidAt(T2)).as(id + " no longer holds").isFalse();
    }
    // A current again, as a new version
    assertThat(currentCommands())
        .singleElement()
        .satisfies(
            r -> {
              assertThat(r.id()).isEqualTo(restoredId);
              assertThat(r.content()).isEqualTo("./gradlew build");
            });
    assertThat(store.get(USER, "A").orElseThrow().validity().isOpenValidity())
        .as("the original keeps its history")
        .isFalse();

    // the journal names the revert, line for line
    var revertLines = lines.stream().filter(l -> l.detail().contains(outcome.revertId())).toList();
    assertThat(revertLines)
        .extracting(AdmissionJournal.Entry::recordId, AdmissionJournal.Entry::outcome)
        .contains(
            org.assertj.core.groups.Tuple.tuple("B", AdmissionJournal.Outcome.RETIRED),
            org.assertj.core.groups.Tuple.tuple("C", AdmissionJournal.Outcome.RETIRED),
            org.assertj.core.groups.Tuple.tuple(restoredId, AdmissionJournal.Outcome.ADMITTED));

    // knownAt before the revert still answers B
    var duringTask = T1B;
    assertThat(store.get(USER, "B").orElseThrow().validity().isValidAt(duringTask, duringTask))
        .isTrue();
    assertThat(store.get(USER, "A").orElseThrow().validity().isValidAt(duringTask, duringTask))
        .isFalse();
    assertThat(store.get(USER, restoredId).orElseThrow().validity().wasKnownAt(duringTask))
        .isFalse();
    // and, as known now, the belief the task replaced held all along
    assertThat(store.get(USER, restoredId).orElseThrow().validity().isValidAt(duringTask)).isTrue();
  }

  @Test
  void revertingTwiceRevertsNothingTheSecondTime() {
    scriptedTask();
    var plan = plan(CODER, T1);
    apply(CODER, T1, plan.fingerprint(), "jordan", WriteAuthority.HUMAN, T2);
    var size = store.size();

    var again = plan(CODER, T1);
    assertThat(again.isEmpty()).isTrue();
    var outcome = apply(CODER, T1, again.fingerprint(), "jordan", WriteAuthority.HUMAN, T2);
    assertThat(outcome.retired()).isEmpty();
    assertThat(outcome.reinstated()).isEmpty();
    assertThat(outcome.reviewItems()).isEmpty();
    assertThat(store.size()).isEqualTo(size);
    assertThat(currentCommands())
        .extracting(MemoryRecord::content)
        .containsExactly("./gradlew build");
  }

  @Test
  void aBeliefSomethingElseSupersededSinceGoesToReviewNotBackSilently() {
    admit(command(USER, "A", "./gradlew build", T0), new float[] {1, 0, 0, 0}, T0);
    admit(command(CODER, "B", "make all", T1), new float[] {0, 1, 0, 0}, T1);
    // the user, not the task, replaced the task's answer afterwards
    admit(command(USER, "D", "bazel build //...", T1B), new float[] {0, 0, 0, 1}, T1B);

    var plan = plan(CODER, T1);
    assertThat(plan.retire()).as("B is no longer current: nothing to retire").isEmpty();
    assertThat(plan.reinstate()).isEmpty();
    assertThat(plan.review())
        .singleElement()
        .satisfies(
            held -> {
              assertThat(held.recordId()).isEqualTo("A");
              assertThat(held.taskWriteId()).isEqualTo("B");
              assertThat(held.currentId()).contains("D");
            });

    var outcome = apply(CODER, T1, plan.fingerprint(), "jordan", WriteAuthority.HUMAN, T2);

    assertThat(outcome.reviewItems()).hasSize(1);
    var item = store.reviewItems(USER, ReviewItem.Status.OPEN).getFirst();
    assertThat(item.id()).isEqualTo(outcome.reviewItems().getFirst());
    assertThat(item.kind()).isEqualTo(ReviewItem.Kind.CONFLICT);
    assertThat(item.incumbentId()).contains("D");
    var held = store.get(USER, item.candidateId()).orElseThrow();
    assertThat(held.content()).isEqualTo("./gradlew build");
    assertThat(held.metadata()).containsEntry(MemoryStore.REVIEW_KEY, "pending");
    assertThat(store.get(USER, "D").orElseThrow().validity().isOpenValidity())
        .as("what replaced the task's write stays the belief until a person decides")
        .isTrue();
  }

  @Test
  void anotherWritersRecordsAreNotPartOfTheTask() {
    scriptedTask();
    admit(
        MemoryRecord.create(
            "E",
            USER,
            MemoryType.SEMANTIC,
            "Jordan likes tabs.",
            Map.of(WriteAuthority.KEY, "HUMAN"),
            T1B),
        new float[] {0, 0, 0, 1},
        T1B);
    assertThat(plan(CODER, T1).retire()).containsExactly("B", "C");
    assertThat(plan(USER, T1).retire())
        .as("the user's own writes, with no agent, are a different writer")
        .containsExactly("E");
  }

  @Test
  void anApplyWhoseSegmentMovedSinceTheDryRunIsRefusedAndRetiresNothing() {
    scriptedTask();
    var plan = plan(CODER, T1);
    admit(
        MemoryRecord.create(
            "F",
            CODER,
            MemoryType.SEMANTIC,
            "Use JDK 25.",
            Map.of(WriteAuthority.KEY, "HUMAN"),
            T1B),
        new float[] {0, 0, 0, 1},
        T1B);

    assertThatThrownBy(
            () -> apply(CODER, T1, plan.fingerprint(), "jordan", WriteAuthority.HUMAN, T2))
        .isInstanceOf(TaskRevertPlan.StaleException.class);
    assertThat(store.get(USER, "B").orElseThrow().validity().isOpenValidity()).isTrue();
  }

  @Test
  void anAuthorityThePolicyDoesNotLetSupersedeIsRefusedAndRetiresNothing() {
    scriptedTask();
    store.writePolicies(WritePolicies.of(WritePolicy.of("ALL", "HUMAN"), Map.of()));
    var plan = plan(CODER, T1);

    assertThatThrownBy(
            () -> apply(CODER, T1, plan.fingerprint(), "coder", WriteAuthority.AGENT, T2))
        .isInstanceOf(TaskRevertPlan.RefusedException.class);
    assertThat(store.get(USER, "B").orElseThrow().validity().isOpenValidity()).isTrue();
    assertThat(lines.getLast().outcome()).isEqualTo(AdmissionJournal.Outcome.REFUSED);
    assertThat(Optional.of(lines.getLast().detail()))
        .hasValueSatisfying(d -> assertThat(d).contains("task revert"));
  }

  /**
   * A task write the update gate held for review (#70) is retired by the revert, and its review
   * item is withdrawn with it, journalled with the revert id: accepting it afterwards would make a
   * retired record the belief, so the attempt is refused and says why.
   */
  @Test
  void revertingAHeldTaskWriteWithdrawsItsReviewItemAndAcceptingItIsRefused() {
    store.reviewQueue(true);
    admit(command(USER, "A", "./gradlew build", T0), new float[] {1, 0, 0, 0}, T0);
    store.admit(
        command(CODER, "P", "make all", T1),
        new float[] {0, 1, 0, 0},
        AdmissionSettings.defaults().withUpdateGate(true, 0.5),
        d -> {},
        T1,
        MemoryStore.CandidateAccess.system("test: writes the engine directly"));
    var item = store.reviewItems(USER, ReviewItem.Status.OPEN).getFirst();
    assertThat(item.candidateId()).isEqualTo("P");

    var plan = plan(CODER, T1);
    assertThat(plan.retire()).containsExactly("P");
    var outcome = apply(CODER, T1, plan.fingerprint(), "jordan", WriteAuthority.HUMAN, T2);

    assertThat(store.reviewItems(USER, ReviewItem.Status.OPEN))
        .as("the held write's review item is withdrawn with it")
        .isEmpty();
    assertThat(store.reviewItems(USER, ReviewItem.Status.RESOLVED))
        .singleElement()
        .satisfies(
            withdrawn -> {
              assertThat(withdrawn.id()).isEqualTo(item.id());
              assertThat(withdrawn.resolution().orElseThrow().reason())
                  .contains(outcome.revertId());
            });
    assertThat(lines)
        .anySatisfy(
            line -> {
              assertThat(line.detail()).contains(outcome.revertId()).contains(item.id());
            });
    assertThatThrownBy(
            () ->
                store.resolve(
                    USER,
                    item.id(),
                    com.integrallis.memory.api.review.ReviewResolution.Action.ACCEPT_CANDIDATE,
                    "jordan",
                    WriteAuthority.HUMAN,
                    com.integrallis.memory.api.provenance.Trust.REPORTED,
                    "accept it anyway",
                    T2.plusSeconds(60)))
        .hasMessageContaining(item.id())
        .hasMessageContaining(outcome.revertId());
    assertThat(currentCommands())
        .extracting(MemoryRecord::id)
        .as("the incumbent the held write never replaced stays the belief")
        .containsExactly("A");
  }

  /** Review B1: a chain the task wrote twice (A, then B, then C) still ends with A current. */
  @Test
  void aTwoStepTaskChainEndsWithTheEarlierBeliefCurrent() {
    admit(command(USER, "A", "./gradlew build", T0), new float[] {1, 0, 0, 0}, T0);
    admit(command(CODER, "B", "make all", T1), new float[] {0, 1, 0, 0}, T1);
    admit(command(CODER, "C", "ninja", T1B), new float[] {0, 0, 1, 0}, T1B);

    var outcome = revert(CODER, T1, T2);

    assertThat(outcome.reinstated())
        .extracting(TaskRevertPlan.Restored::incumbentId)
        .containsExactly("A");
    assertThat(currentCommands())
        .singleElement()
        .satisfies(r -> assertThat(r.id()).isEqualTo(outcome.reinstated().getFirst().restoredId()));
  }

  /**
   * Review S2: a record another writer put in the middle of the chain (A user, B task, D user, E
   * task) means A is not the task's to restore: D comes back, A goes to review.
   */
  @Test
  void aForeignRecordInTheChainSendsTheEarlierBeliefToReview() {
    admit(command(USER, "A", "./gradlew build", T0), new float[] {1, 0, 0, 0}, T0);
    admit(command(CODER, "B", "make all", T1), new float[] {0, 1, 0, 0}, T1);
    admit(
        command(USER, "D", "bazel build", Instant.parse("2026-03-03T06:00:00Z")),
        new float[] {0, 0, 1, 0},
        Instant.parse("2026-03-03T06:00:00Z"));
    admit(command(CODER, "E", "ninja", T1B), new float[] {0, 0, 0, 1}, T1B);

    var plan = plan(CODER, T1);
    assertThat(plan.reinstate()).containsExactly(new TaskRevertPlan.Reinstatement("D", "E"));
    assertThat(plan.review()).extracting(TaskRevertPlan.Held::recordId).containsExactly("A");

    revert(CODER, T1, T2);
    assertThat(currentCommands()).extracting(MemoryRecord::content).containsExactly("bazel build");
  }

  /**
   * Review S3: the reinstated version does not stand beside its original in time travel. Read as
   * known now, only the new version holds before the task; read as known before the revert, nothing
   * changed.
   */
  @Test
  void timeTravelSeesOneBeliefAsKnownNowAndTheOldAnswersAsKnownBefore() {
    scriptedTask();
    var beforeTask = Instant.parse("2026-03-02T12:00:00Z");
    revert(CODER, T1, T2);

    assertThat(validAt(beforeTask, T2.plusSeconds(1))).containsExactly("./gradlew build");
    assertThat(validAt(T1B, T2.plusSeconds(1))).containsExactly("./gradlew build");
    assertThat(validAt(beforeTask, T1B)).containsExactly("./gradlew build");
    assertThat(validAt(T1B, T1B)).containsExactly("make all");
    var original = store.get(USER, "A").orElseThrow();
    assertThat(original.validity().isValidAt(beforeTask, T2.plusSeconds(1)))
        .as("the original no longer holds as known now: its version does")
        .isFalse();
  }

  /** Review S4: a belief retracted after the task superseded it is not reported as reinstated. */
  @Test
  void aBeliefRetractedSinceIsLeftAloneAndNeverReportedReinstated() {
    admit(command(USER, "A", "./gradlew build", T0), new float[] {1, 0, 0, 0}, T0);
    admit(command(CODER, "B", "make all", T1), new float[] {0, 1, 0, 0}, T1);
    store.invalidate(
        USER,
        "A",
        com.integrallis.memory.api.temporal.InvalidationClaim.of(
            T1B, com.integrallis.memory.api.temporal.InvalidationReason.RETRACTED, "jordan", T1B));

    var plan = plan(CODER, T1);
    assertThat(plan.reinstate()).isEmpty();
    assertThat(plan.left()).extracting(TaskRevertPlan.Held::recordId).containsExactly("A");
    var outcome = revert(CODER, T1, T2);
    assertThat(outcome.reinstated()).isEmpty();
    assertThat(currentCommands()).isEmpty();
  }

  /** Review N1: applying the same dry run again is a no-op, not a conflict. */
  @Test
  void applyingTheSameDryRunTwiceIsANoOp() {
    scriptedTask();
    var plan = plan(CODER, T1);
    var first = apply(CODER, T1, plan.fingerprint(), "jordan", WriteAuthority.HUMAN, T2);
    var size = store.size();
    var second = apply(CODER, T1, plan.fingerprint(), "jordan", WriteAuthority.HUMAN, T2);
    assertThat(second.revertId()).isEqualTo(first.revertId());
    assertThat(second.retired()).isEmpty();
    assertThat(second.reinstated()).isEmpty();
    assertThat(store.size()).isEqualTo(size);
  }

  /** Review N4: the task deleting its own write is the task's doing; the belief comes back. */
  @Test
  void aWriteTheTaskDeletedItselfStillReinstatesWhatItSuperseded() {
    admit(command(USER, "A", "./gradlew build", T0), new float[] {1, 0, 0, 0}, T0);
    admit(command(CODER, "B", "make all", T1), new float[] {0, 1, 0, 0}, T1);
    store.invalidate(
        USER,
        "B",
        com.integrallis.memory.api.temporal.InvalidationClaim.of(
            T1B, com.integrallis.memory.api.temporal.InvalidationReason.RETRACTED, "coder", T1B));

    var plan = plan(CODER, T1);
    assertThat(plan.reinstate()).containsExactly(new TaskRevertPlan.Reinstatement("A", "B"));
    revert(CODER, T1, T2);
    assertThat(currentCommands())
        .extracting(MemoryRecord::content)
        .containsExactly("./gradlew build");
  }

  /**
   * Review of #647: after the task retracts its own write, the user retracting it too is another
   * writer's statement, not a redundant one. It must land, so the write counts as closed by
   * something other than the task and the belief goes to review rather than back silently.
   */
  @Test
  void aUsersRetractionAfterTheTasksOwnIsKeptAndSendsTheBeliefToReview() {
    admit(command(USER, "A", "./gradlew build", T0), new float[] {1, 0, 0, 0}, T0);
    admit(command(CODER, "B", "make all", T1), new float[] {0, 1, 0, 0}, T1);
    store.invalidate(
        USER,
        "B",
        com.integrallis.memory.api.temporal.InvalidationClaim.of(
            T1B, com.integrallis.memory.api.temporal.InvalidationReason.RETRACTED, "coder", T1B));
    var later = T1B.plusSeconds(60);
    store.invalidate(
        USER,
        "B",
        com.integrallis.memory.api.temporal.InvalidationClaim.of(
            later,
            com.integrallis.memory.api.temporal.InvalidationReason.RETRACTED,
            "jordan",
            later));

    assertThat(store.get(USER, "B").orElseThrow().validity().invalidations()).hasSize(2);
    var plan = plan(CODER, T1);
    assertThat(plan.reinstate()).isEmpty();
    assertThat(plan.review())
        .singleElement()
        .satisfies(
            held -> assertThat(held.kind()).isEqualTo(TaskRevertPlan.Held.Kind.CLOSED_SINCE));
  }

  /** Review N5 (decision): a pin holds; a pinned task write goes to review instead of retiring. */
  @Test
  void aPinnedTaskWriteIsNotRetiredButGoesToReview() {
    admit(command(USER, "A", "./gradlew build", T0), new float[] {1, 0, 0, 0}, T0);
    var pinned = new java.util.HashMap<>(command(CODER, "B", "make all", T1).metadata());
    pinned.put(LifecycleMaintenance.PINNED_KEY, "true");
    admit(
        MemoryRecord.create("B", CODER, MemoryType.SEMANTIC, "make all", pinned, T1),
        new float[] {0, 1, 0, 0},
        T1);

    var plan = plan(CODER, T1);
    assertThat(plan.retire()).isEmpty();
    assertThat(plan.review())
        .singleElement()
        .satisfies(
            held -> {
              assertThat(held.recordId()).isEqualTo("B");
              assertThat(held.kind()).isEqualTo(TaskRevertPlan.Held.Kind.PINNED);
            });
    var outcome = revert(CODER, T1, T2);
    assertThat(outcome.reviewItems()).hasSize(1);
    assertThat(store.reviewItems(USER, ReviewItem.Status.OPEN).getFirst().candidateId())
        .isEqualTo("B");
    assertThat(currentCommands()).extracting(MemoryRecord::id).containsExactly("B");
  }

  /** Review S5: an upper bound on the window, and engine-authored versions are never the task's. */
  @Test
  void theWindowHasAnUpperBoundAndEngineVersionsAreNotTaskWrites() {
    scriptedTask();
    admit(
        MemoryRecord.create(
            "L",
            CODER,
            MemoryType.SEMANTIC,
            "A later task's note.",
            Map.of(WriteAuthority.KEY, "HUMAN"),
            T2),
        new float[] {0, 0, 0, 1},
        T2);
    admit(
        MemoryRecord.create(
            "S",
            CODER,
            MemoryType.SEMANTIC,
            "A summary the engine wrote.",
            Map.of(WriteAuthority.KEY, "CONSOLIDATION"),
            T1B),
        new float[] {1, 1, 0, 0},
        T1B);
    var bounded = store.planTaskRevert(CODER, T1, T2, MemoryStore.CandidateAccess.system("test"));
    assertThat(bounded.retire()).containsExactly("B", "C");
    assertThat(plan(CODER, T1).retire()).containsExactly("B", "C", "L");
  }

  /**
   * Review B2 at the engine: a record outside the caller's access is neither listed nor retired.
   */
  @Test
  void aRecordOutsideTheCallersAccessIsNeitherListedNorRetired() {
    scriptedTask();
    var view = MemoryStore.CandidateAccess.of("test: not C", r -> !r.id().equals("C"));
    var plan = store.planTaskRevert(CODER, T1, null, view);
    assertThat(plan.retire()).containsExactly("B");
    store.applyTaskRevert(
        CODER,
        T1,
        null,
        plan.fingerprint(),
        "jordan",
        WriteAuthority.HUMAN,
        com.integrallis.memory.api.admission.AdmissionSettings.defaults(),
        T2,
        view);
    assertThat(store.get(USER, "C").orElseThrow().validity().isOpenValidity()).isTrue();
  }

  /** Review S1: an AGENT-authority revert may not retire a HUMAN-authored record. */
  @Test
  void anAgentAuthorityMayNotRetireAHumanAuthoredRecord() {
    scriptedTask();
    var plan = plan(CODER, T1);
    assertThatThrownBy(
            () -> apply(CODER, T1, plan.fingerprint(), "coder", WriteAuthority.AGENT, T2))
        .isInstanceOf(TaskRevertPlan.RefusedException.class)
        .hasMessageContaining("HUMAN");
    assertThat(store.get(USER, "B").orElseThrow().validity().isOpenValidity()).isTrue();
  }

  /**
   * Review N2, N3, S6: the journal follows the original to its reinstated version, a revert line
   * names the agent whose record it is, and a claim left standing appears in its incumbent's
   * history.
   */
  @Test
  void theJournalFollowsTheRevertAndAnUnseatedClaimReachesItsIncumbentsHistory() {
    scriptedTask();
    var outcome = revert(CODER, T1, T2);
    var restored = outcome.reinstated().getFirst().restoredId();
    assertThat(store.journalHistory(USER, "A").orElseThrow())
        .extracting(AdmissionJournal.Entry::recordId)
        .contains(restored);
    assertThat(lines)
        .filteredOn(l -> l.detail().contains(outcome.revertId()) && l.recordId().equals("B"))
        .allSatisfy(l -> assertThat(l.agent()).contains("coder"));

    var trusted =
        new java.util.HashMap<String, String>(
            Map.of(
                "subject",
                "riley",
                "predicate",
                "prefers",
                "trust",
                "AUTHORITATIVE",
                WriteAuthority.KEY,
                "HUMAN"));
    admit(
        MemoryRecord.create("u0", USER, MemoryType.SEMANTIC, "Riley prefers tea.", trusted, T0),
        new float[] {1, 0, 0, 1},
        T0);
    var reported = new java.util.HashMap<String, String>(trusted);
    reported.put("trust", "REPORTED");
    admit(
        MemoryRecord.create("u1", USER, MemoryType.SEMANTIC, "Riley prefers coffee.", reported, T1),
        new float[] {0, 1, 1, 0},
        T1);
    assertThat(store.journalHistory(USER, "u0").orElseThrow())
        .extracting(AdmissionJournal.Entry::recordId, AdmissionJournal.Entry::outcome)
        .contains(
            org.assertj.core.groups.Tuple.tuple(
                "u1", AdmissionJournal.Outcome.SUPERSESSION_REFUSED));
  }

  /**
   * #293 re-review: recall reads validity as known at {@code knownAt}, so after a revert a
   * time-travel recall as of earlier knowledge still finds the original, and as known now finds its
   * reinstated version.
   */
  @Test
  void recallAsOfEarlierKnowledgeFindsTheOriginalAfterARevert() {
    admit(command(USER, "A", "./gradlew build", T0), new float[] {1, 0, 0, 0}, T0);
    admit(command(CODER, "B", "make all", T1), new float[] {0, 1, 0, 0}, T1);
    var outcome = revert(CODER, T1, T2);
    var restored = outcome.reinstated().getFirst().restoredId();
    var mid = Instant.parse("2026-03-02T12:00:00Z");
    var later = Instant.parse("2026-03-05T00:00:00Z");
    java.util.function.Function<com.integrallis.memory.api.query.MemoryFilter, List<String>>
        recall =
            filter ->
                store
                    .recall(USER, "build make", new float[] {1, 1, 0, 0}, 10, filter, later, false)
                    .stream()
                    .map(MemoryRecord::id)
                    .toList();

    assertThat(
            recall.apply(
                com.integrallis.memory.api.query.MemoryFilter.any().validAt(mid).knownAt(T1B)))
        .containsExactly("A");
    assertThat(recall.apply(com.integrallis.memory.api.query.MemoryFilter.any().asOf(mid)))
        .containsExactly("A");
    assertThat(
            recall.apply(
                com.integrallis.memory.api.query.MemoryFilter.any().validAt(T1B).knownAt(T1B)))
        .containsExactly("B");
    assertThat(recall.apply(com.integrallis.memory.api.query.MemoryFilter.any().validAt(mid)))
        .containsExactly(restored);
  }
}
