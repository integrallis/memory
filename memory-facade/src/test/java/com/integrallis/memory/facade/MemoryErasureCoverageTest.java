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
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

import com.integrallis.memory.api.admission.AdmissionJournal;
import com.integrallis.memory.api.erasure.ForgetSelector;
import com.integrallis.memory.api.extraction.WorkingMemoryListener;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.review.ReviewItem;
import com.integrallis.memory.api.security.Principal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * #300: segment erasure reaches every per-segment store the facade holds, not only long-term
 * records. Each test stages something in one store, erases the segment, and asserts that store no
 * longer holds it, while the same store's data for another segment survives (so a test cannot pass
 * because the store was emptied wholesale or never written).
 *
 * <p>The stores and where each is checked are listed in docs/erasure.md's coverage table.
 */
class MemoryErasureCoverageTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final MemoryScope SESSION = JORDAN.withSession("chat-1");
  private static final Principal SELF = Principal.user("jordan", "acme");
  private static final MemoryScope RILEY = MemoryScope.of("acme", "riley");
  private static final MemoryScope RILEY_SESSION = RILEY.withSession("chat-9");
  private static final Principal RILEY_SELF = Principal.user("riley", "acme");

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

  /** What the session listener heard: reason and staged ids, per call. */
  private final List<String> heard = Collections.synchronizedList(new ArrayList<>());

  private final List<AdmissionJournal.Entry> lines =
      Collections.synchronizedList(new ArrayList<>());
  private Memory memory;

  @BeforeEach
  void setUp() {
    memory =
        Memory.builder()
            .embedder(EMBEDDER)
            .sessionListener(
                new WorkingMemoryListener() {
                  @Override
                  public void stagedDiscarded(
                      MemoryScope session,
                      WorkingMemoryListener.Discard reason,
                      List<MemoryRecord> discarded) {
                    heard.add(
                        reason + " " + discarded.stream().map(MemoryRecord::id).sorted().toList());
                  }
                })
            .build();
    memory.engine().admissionJournal(AdmissionJournal.inMemory(lines));
  }

  @AfterEach
  void tearDown() {
    memory.close();
  }

  private MemoryRecord staged(MemoryScope session, String id, String text) {
    return MemoryRecord.create(
        id,
        session,
        MemoryType.SEMANTIC.id(),
        text,
        Map.of("subject", "jordan", "predicate", "allergy"),
        memory.now());
  }

  private void stageIn(Principal who, MemoryScope session, String id, String text) {
    memory.append(who, session, MemoryMessage.user("Turn: " + text, memory.now()));
    memory.sessions().stage(session, staged(session, id, text), memory.now(), java.util.Map.of());
  }

  @Test
  void erasureRemovesTheSegmentsSessionsTheirTurnsAndTheirStagedMemories() {
    stageIn(SELF, SESSION, "staged-1", "Jordan is allergic to penicillin.");
    stageIn(RILEY_SELF, RILEY_SESSION, "staged-r", "Riley keeps bees.");

    memory.erase(SELF, JORDAN, "req-1");

    assertThat(memory.session(SELF, SESSION)).isEmpty();
    assertThat(memory.sessions().listSessions(JORDAN)).isEmpty();
    assertThat(memory.promote(SELF, SESSION).written()).isZero();
    assertThat(memory.engine().records(JORDAN)).isEmpty();
    assertThat(memory.recall(SELF, JORDAN, "penicillin allergy", 10)).isEmpty();
    // Another segment's session is untouched.
    assertThat(memory.session(RILEY_SELF, RILEY_SESSION).orElseThrow().staged())
        .extracting(MemoryRecord::id)
        .containsExactly("staged-r");
  }

  @Test
  void anOpenTaskInAnErasedSegmentSettlesWithNothingAndWritesNothing() {
    var task = memory.openTask(SELF, JORDAN, TaskOptions.defaults());
    var note = task.note("Jordan's deploy key is in the vault.");
    task.succeed(TaskEvidence.by(WriteAuthority.VERIFIER));

    memory.erase(SELF, JORDAN, "req-2");

    assertThat(memory.task(SELF, JORDAN, task.id())).isEmpty();
    assertThatIllegalStateException().isThrownBy(() -> task.note("After the erasure."));
    lines.clear();
    task.close();
    assertThat(task.result().orElseThrow().settlement()).isEqualTo(TaskResult.Settlement.NOT_LIVE);
    assertThat(task.result().orElseThrow().promoted()).isZero();
    assertThat(memory.engine().records(JORDAN)).isEmpty();
    assertThat(memory.recall(SELF, JORDAN, "deploy key vault", 10)).isEmpty();
    // Nothing about the task reaches the trail after the erasure.
    assertThat(lines).isEmpty();
    assertThat(heard).contains("ERASED [" + note.id() + "]");
  }

  /**
   * The erasure journals no line per staged memory: the content-free {@code EXCISED} line is the
   * only one the erase rules let survive, and a {@code RETIRED} line carries the claim's subject
   * and predicate. The discard is counted and announced instead.
   */
  @Test
  void erasedStagedMemoriesAreCountedAndAnnouncedButNeverJournalled() {
    stageIn(SELF, SESSION, "staged-1", "Jordan is allergic to penicillin.");
    stageIn(SELF, JORDAN.withSession("chat-2"), "staged-2", "Jordan lives in Leeds.");

    memory.erase(SELF, JORDAN, "req-3");

    assertThat(memory.sessionDiscards().stagedErased()).isEqualTo(2);
    assertThat(heard).contains("ERASED [staged-1]", "ERASED [staged-2]");
    var segment = JORDAN.segmentKey();
    assertThat(lines.stream().filter(l -> l.scope().equals(segment)))
        .allSatisfy(
            line -> {
              assertThat(line.outcome()).isEqualTo(AdmissionJournal.Outcome.EXCISED);
              assertThat(line.subject()).isEmpty();
              assertThat(line.predicate()).isEmpty();
            });
  }

  /** #305's status record of a settled task names the task and its outcome: it goes too. */
  @Test
  void erasureRemovesTheStatusRecordsOfSettledTasks() {
    var mine = memory.openTask(SELF, JORDAN, TaskOptions.defaults());
    mine.note("Jordan's note.");
    mine.fail("tests red");
    mine.close();
    var theirs = memory.openTask(RILEY_SELF, RILEY, TaskOptions.defaults());
    theirs.fail("tests red");
    theirs.close();
    assertThat(memory.taskStatus(SELF, JORDAN, mine.id())).isPresent();

    memory.erase(SELF, JORDAN, "req-7");

    assertThat(memory.taskStatus(SELF, JORDAN, mine.id())).isEmpty();
    assertThat(memory.taskStatus(RILEY_SELF, RILEY, theirs.id())).isPresent();
  }

  @Test
  void erasureDropsTheSegmentsDreamingProposals() {
    memory.remember(
        SELF,
        MemoryRecord.create(
            "m1",
            JORDAN,
            "semantic",
            "Jordan likes tea.",
            Map.of("authority", "HUMAN"),
            memory.now()));
    memory.remember(
        RILEY_SELF,
        MemoryRecord.create(
            "r1",
            RILEY,
            "semantic",
            "Riley likes jam.",
            Map.of("authority", "HUMAN"),
            memory.now()));
    var mine = memory.dream(SELF, JORDAN);
    var theirs = memory.dream(RILEY_SELF, RILEY);

    memory.erase(SELF, JORDAN, "req-4");

    assertThat(memory.proposals(SELF, JORDAN)).isEmpty();
    assertThat(memory.dreaming().proposal(mine.id())).isEmpty();
    assertThat(memory.dreaming().proposal(theirs.id())).isPresent();
  }

  @Test
  void erasureSpendsTheSegmentsForgetPreviews() {
    memory.remember(
        SELF,
        MemoryRecord.create(
            "m1",
            JORDAN,
            "episodic",
            "Jordan flew to Oslo.",
            Map.of("authority", "HUMAN"),
            memory.now()));
    memory.remember(
        RILEY_SELF,
        MemoryRecord.create(
            "r1",
            RILEY,
            "episodic",
            "Riley flew to Rome.",
            Map.of("authority", "HUMAN"),
            memory.now()));
    var mine = memory.forgetPreview(SELF, JORDAN, ForgetSelector.ofType("episodic"));
    var theirs = memory.forgetPreview(RILEY_SELF, RILEY, ForgetSelector.ofType("episodic"));

    memory.erase(SELF, JORDAN, "req-5");

    assertThatIllegalStateException()
        .isThrownBy(
            () ->
                memory.forgetApply(
                    SELF, JORDAN, mine.previewId(), null, WriteAuthority.HUMAN, "after"));
    assertThat(
            memory
                .forgetApply(
                    RILEY_SELF, RILEY, theirs.previewId(), null, WriteAuthority.HUMAN, "ok")
                .forgotten())
        .containsExactly("r1");
  }

  @Test
  void theReviewQueueGoesWithTheSegment() {
    memory.engine().reviewQueue(true);
    for (var trust : List.of("authoritative", "untrusted")) {
      memory.remember(
          SELF,
          MemoryRecord.create(
              "c-" + trust,
              JORDAN,
              "semantic",
              "The API freezes " + trust + ".",
              Map.of("subject", "api", "predicate", "freeze", "trust", trust, "authority", "AGENT"),
              memory.now()));
    }
    assertThat(memory.reviewItems(SELF, JORDAN, ReviewItem.Status.OPEN)).isNotEmpty();

    memory.erase(SELF, JORDAN, "req-6");

    assertThat(memory.reviewItems(SELF, JORDAN, ReviewItem.Status.OPEN)).isEmpty();
  }
}
