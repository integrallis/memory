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

  private List<MemoryRecord> currentCommands() {
    return store.history(USER, "build", "command").stream()
        .filter(r -> r.validity().isOpenValidity() && r.validity().isCurrentRecord())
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

    var plan = store.planTaskRevert(CODER, T1);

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
    var plan = store.planTaskRevert(CODER, T1);

    var outcome =
        store.applyTaskRevert(CODER, T1, plan.fingerprint(), "jordan", WriteAuthority.HUMAN, T2);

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
    var plan = store.planTaskRevert(CODER, T1);
    store.applyTaskRevert(CODER, T1, plan.fingerprint(), "jordan", WriteAuthority.HUMAN, T2);
    var size = store.size();

    var again = store.planTaskRevert(CODER, T1);
    assertThat(again.isEmpty()).isTrue();
    var outcome =
        store.applyTaskRevert(CODER, T1, again.fingerprint(), "jordan", WriteAuthority.HUMAN, T2);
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

    var plan = store.planTaskRevert(CODER, T1);
    assertThat(plan.retire()).as("B is no longer current: nothing to retire").isEmpty();
    assertThat(plan.reinstate()).isEmpty();
    assertThat(plan.review())
        .singleElement()
        .satisfies(
            held -> {
              assertThat(held.incumbentId()).isEqualTo("A");
              assertThat(held.taskWriteId()).isEqualTo("B");
              assertThat(held.currentId()).contains("D");
            });

    var outcome =
        store.applyTaskRevert(CODER, T1, plan.fingerprint(), "jordan", WriteAuthority.HUMAN, T2);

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
    assertThat(store.planTaskRevert(CODER, T1).retire()).containsExactly("B", "C");
    assertThat(store.planTaskRevert(USER, T1).retire())
        .as("the user's own writes, with no agent, are a different writer")
        .containsExactly("E");
  }

  @Test
  void anApplyWhoseSegmentMovedSinceTheDryRunIsRefusedAndRetiresNothing() {
    scriptedTask();
    var plan = store.planTaskRevert(CODER, T1);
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
            () ->
                store.applyTaskRevert(
                    CODER, T1, plan.fingerprint(), "jordan", WriteAuthority.HUMAN, T2))
        .isInstanceOf(TaskRevertPlan.StaleException.class);
    assertThat(store.get(USER, "B").orElseThrow().validity().isOpenValidity()).isTrue();
  }

  @Test
  void anAuthorityThePolicyDoesNotLetSupersedeIsRefusedAndRetiresNothing() {
    scriptedTask();
    store.writePolicies(WritePolicies.of(WritePolicy.of("ALL", "HUMAN"), Map.of()));
    var plan = store.planTaskRevert(CODER, T1);

    assertThatThrownBy(
            () ->
                store.applyTaskRevert(
                    CODER, T1, plan.fingerprint(), "coder", WriteAuthority.AGENT, T2))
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

    var plan = store.planTaskRevert(CODER, T1);
    assertThat(plan.retire()).containsExactly("P");
    var outcome =
        store.applyTaskRevert(CODER, T1, plan.fingerprint(), "jordan", WriteAuthority.HUMAN, T2);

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
                    "accept it anyway",
                    T2.plusSeconds(60)))
        .hasMessageContaining(item.id())
        .hasMessageContaining(outcome.revertId());
    assertThat(currentCommands())
        .extracting(MemoryRecord::id)
        .as("the incumbent the held write never replaced stays the belief")
        .containsExactly("A");
  }
}
