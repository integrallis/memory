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
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

import com.integrallis.memory.api.admission.AdmissionJournal;
import com.integrallis.memory.api.admission.AdmissionJournal.Outcome;
import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.MemoryGovernor;
import com.integrallis.memory.api.admission.WritePolicies;
import com.integrallis.memory.api.extraction.WorkingMemoryListener;
import com.integrallis.memory.api.extraction.WorkingMemoryListener.Discard;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.model.WorkingMemory;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * #292's seams in the session tier: stage one candidate into a live session, discard a session for
 * a task's reason through #294's chokepoint, move a child's staging area into its parent without
 * reporting a discard, promote under a caller-chosen authority, and report what promotion refused
 * and queued for review. The task scope in the facade is built from these and nothing else.
 */
class TaskStagingTest {

  private static final MemoryScope SEGMENT = MemoryScope.of("acme", "jordan");
  private static final MemoryScope PARENT = SEGMENT.withSession("task-1");
  private static final MemoryScope CHILD = SEGMENT.withSession("task-1.1");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");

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
  private final List<Discard> heard = Collections.synchronizedList(new ArrayList<>());

  private MemoryStore longTerm;
  private WorkingMemorySessions sessions;

  @BeforeEach
  void setUp() {
    longTerm =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(4),
            null,
            RetrievalSettings.defaults().semanticOnly());
    longTerm.admissionJournal(AdmissionJournal.inMemory(lines));
    sessions =
        new WorkingMemorySessions(
            new InMemoryDocumentStore(),
            longTerm,
            new WorkingMemoryListener() {
              @Override
              public void stagedDiscarded(
                  MemoryScope session, Discard reason, List<MemoryRecord> discarded) {
                heard.add(reason);
              }
            });
    sessions.save(WorkingMemory.create(PARENT, T0));
    sessions.save(WorkingMemory.create(CHILD, T0));
  }

  @AfterEach
  void tearDown() {
    longTerm.close();
  }

  private static MemoryRecord note(MemoryScope scope, String id, String text) {
    return MemoryRecord.create(id, scope, MemoryType.SEMANTIC, text, Map.of(), T0);
  }

  private static MemoryRecord claim(MemoryScope scope, String id, String text, String trust) {
    return MemoryRecord.create(
        id,
        scope,
        MemoryType.SEMANTIC,
        text,
        Map.of("subject", "build", "predicate", "tool", "trust", trust),
        T0);
  }

  private com.integrallis.memory.api.model.PromotionResult promote(
      MemoryScope scope, WriteAuthority authority) {
    return sessions.promote(
        scope,
        EMBEDDER,
        AdmissionSettings.defaults(),
        MemoryGovernor.none(),
        T0.plusSeconds(1),
        true,
        authority,
        com.integrallis.memory.api.provenance.Trust.REPORTED,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"),
        java.util.Map.of());
  }

  @Test
  void aStagedNoteStaysOutOfLongTermMemoryUntilPromoted() {
    sessions.stage(PARENT, note(PARENT, "n-1", "The build uses Gradle."), T0, java.util.Map.of());

    assertThat(sessions.get(PARENT, T0).orElseThrow().staged())
        .extracting(MemoryRecord::id)
        .containsExactly("n-1");
    assertThat(longTerm.records(SEGMENT)).isEmpty();
    assertThat(lines).isEmpty();
  }

  @Test
  void stagingIntoASessionThatIsNotLiveIsRefused() {
    var absent = SEGMENT.withSession("no-such-task");
    assertThatIllegalStateException()
        .isThrownBy(() -> sessions.stage(absent, note(absent, "n-1", "x"), T0, java.util.Map.of()))
        .withMessageContaining("no-such-task");
  }

  @Test
  void aFailedTaskDiscardsThroughTheChokepointWithItsOwnReason() {
    sessions.stage(PARENT, note(PARENT, "n-1", "The build uses Gradle."), T0, java.util.Map.of());
    sessions.stage(
        PARENT, note(PARENT, "n-2", "Tests live under src/test."), T0, java.util.Map.of());

    sessions.delete(PARENT, Discard.FAILED, "task task-1 failed: tests red", T0);

    assertThat(sessions.get(PARENT, T0)).isEmpty();
    var retired = lines.stream().filter(l -> l.outcome() == Outcome.RETIRED).toList();
    assertThat(retired).extracting(AdmissionJournal.Entry::recordId).containsExactly("n-1", "n-2");
    assertThat(retired)
        .allSatisfy(
            line ->
                assertThat(line.detail())
                    .contains("session task-1")
                    .contains("task task-1 failed: tests red")
                    .contains("2 staged"));
    assertThat(heard).containsExactly(Discard.FAILED);
    assertThat(sessions.discards().stagedFailed()).isEqualTo(2);
    assertThat(sessions.discards().stagedCleared()).isZero();
    assertThat(longTerm.records(SEGMENT)).isEmpty();
  }

  @Test
  void eachTaskReasonHasItsOwnCounter() {
    sessions.stage(PARENT, note(PARENT, "n-1", "a"), T0, java.util.Map.of());
    sessions.delete(PARENT, Discard.ABANDONED, "closed without an outcome", T0);
    sessions.stage(CHILD, note(CHILD, "n-2", "b"), T0, java.util.Map.of());
    sessions.delete(CHILD, Discard.UNVERIFIED, "outcome gate", T0);

    var discards = sessions.discards();
    assertThat(discards.stagedAbandoned()).isEqualTo(1);
    assertThat(discards.stagedUnverified()).isEqualTo(1);
    assertThat(heard).containsExactly(Discard.ABANDONED, Discard.UNVERIFIED);
  }

  @Test
  void aChildsStagingAreaMovesIntoItsParentWithoutADiscard() {
    sessions.stage(PARENT, note(PARENT, "n-1", "Parent's note."), T0, java.util.Map.of());
    sessions.stage(CHILD, note(CHILD, "n-2", "Child's note."), T0, java.util.Map.of());

    var moved = sessions.moveStaged(CHILD, PARENT, T0);

    assertThat(moved).isEqualTo(1);
    assertThat(sessions.get(CHILD, T0)).isEmpty();
    assertThat(sessions.get(PARENT, T0).orElseThrow().staged())
        .extracting(MemoryRecord::id)
        .containsExactly("n-1", "n-2");
    assertThat(lines).isEmpty();
    assertThat(heard).isEmpty();
    assertThat(longTerm.records(SEGMENT)).isEmpty();
  }

  @Test
  void promotionStampsTheCallersAuthorityOnlyWhereNoneIsDeclared() {
    sessions.stage(PARENT, note(PARENT, "n-1", "Unstated."), T0, java.util.Map.of());
    sessions.stage(
        PARENT,
        note(PARENT, "n-2", "Declared.").withMetadata(WriteAuthority.KEY, "HOOK"),
        T0,
        java.util.Map.of());

    var result = promote(PARENT, WriteAuthority.VERIFIER);

    assertThat(result.admitted()).isEqualTo(2);
    assertThat(longTerm.get(SEGMENT, "n-1").orElseThrow().metadata())
        .containsEntry(WriteAuthority.KEY, "VERIFIER");
    assertThat(longTerm.get(SEGMENT, "n-2").orElseThrow().metadata())
        .containsEntry(WriteAuthority.KEY, "HOOK");
  }

  @Test
  void promotionCountsWhatThePolicyRefused() {
    longTerm.writePolicies(WritePolicies.parse("HUMAN,AGENT", "ALL", ""));
    sessions.stage(
        PARENT, note(PARENT, "n-1", "Refused for its authority."), T0, java.util.Map.of());

    var result = promote(PARENT, WriteAuthority.VERIFIER);

    assertThat(result.refused()).isEqualTo(1);
    assertThat(result.admitted()).isZero();
    assertThat(longTerm.records(SEGMENT)).isEmpty();
    assertThat(lines).extracting(AdmissionJournal.Entry::outcome).containsExactly(Outcome.REFUSED);
  }

  @Test
  void promotionCountsWhatItLeftStandingAndWhatTheQueueHolds() {
    longTerm.reviewQueue(true);
    longTerm.admit(
        claim(SEGMENT, "old", "The build uses Maven.", "authoritative")
            .withMetadata(WriteAuthority.KEY, "HUMAN"),
        EMBEDDER.embed("The build uses Maven."),
        AdmissionSettings.defaults(),
        MemoryGovernor.none(),
        T0,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));
    sessions.stage(
        PARENT,
        claim(PARENT, "n-1", "The build uses Gradle.", "untrusted"),
        T0,
        java.util.Map.of());

    var result = promote(PARENT, WriteAuthority.AGENT);

    assertThat(result.leftStanding()).isEqualTo(1);
    assertThat(result.queuedForReview()).isEqualTo(1);
    assertThat(
            longTerm.reviewItems(SEGMENT, com.integrallis.memory.api.review.ReviewItem.Status.OPEN))
        .hasSize(1);
  }

  @Test
  void withTheQueueOffNothingIsCountedAsQueued() {
    longTerm.admit(
        claim(SEGMENT, "old", "The build uses Maven.", "authoritative")
            .withMetadata(WriteAuthority.KEY, "HUMAN"),
        EMBEDDER.embed("The build uses Maven."),
        AdmissionSettings.defaults(),
        MemoryGovernor.none(),
        T0,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));
    sessions.stage(
        PARENT,
        claim(PARENT, "n-1", "The build uses Gradle.", "untrusted"),
        T0,
        java.util.Map.of());

    var result = promote(PARENT, WriteAuthority.AGENT);

    assertThat(result.leftStanding()).isEqualTo(1);
    assertThat(result.queuedForReview()).isZero();
  }

  @Test
  void aTaskSettlementIsOneJournalLineNamingTheTask() {
    longTerm.journalTaskSettled(
        SEGMENT, "task-1", "task task-1 succeeded: promoted 2", WriteAuthority.VERIFIER, T0);

    assertThat(lines).hasSize(1);
    var line = lines.getFirst();
    assertThat(line.outcome()).isEqualTo(Outcome.TASK_SETTLED);
    assertThat(line.recordId()).isEqualTo(MemoryStore.TASK_LINE);
    assertThat(line.otherId()).contains("task-1");
    assertThat(line.authority()).contains(WriteAuthority.VERIFIER);
    assertThat(line.detail()).isEqualTo("task task-1 succeeded: promoted 2");
  }
}
