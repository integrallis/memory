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

import com.integrallis.memory.api.admission.AdmissionJournal;
import com.integrallis.memory.api.admission.AdmissionJournal.Outcome;
import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.extraction.WorkingMemoryListener;
import com.integrallis.memory.api.extraction.WorkingMemoryListener.Discard;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.model.WorkingMemory;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.FileDocumentStore;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * #294: staged memories never vanish unobserved. Every path that drops a staged candidate without
 * promoting it -- session expiry seen on read, expiry found by a sweep, an explicit clear, and a
 * save that replaces the staging area -- writes one RETIRED journal line per candidate, tells the
 * listener, and moves a counter. Promotion is the one path that empties the staging area without
 * them, because admission journals each candidate itself.
 */
class StagedDiscardJournalTest {

  private static final MemoryScope SEGMENT = MemoryScope.of("acme", "jordan");
  private static final MemoryScope SESSION = SEGMENT.withSession("s-1");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Duration TTL = Duration.ofMillis(500);

  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var vector = new float[3];
          vector[Math.floorMod(text.isEmpty() ? 0 : text.charAt(0), 3)] = 1;
          return vector;
        }

        @Override
        public int dimension() {
          return 3;
        }
      };

  /** The clock both the session store and the test read, advanced by hand. */
  private final AtomicReference<Instant> clock = new AtomicReference<>(T0);

  private final List<AdmissionJournal.Entry> lines =
      Collections.synchronizedList(new ArrayList<>());
  private final List<Heard> heard = Collections.synchronizedList(new ArrayList<>());

  private record Heard(MemoryScope session, Discard reason, List<String> ids) {}

  private final WorkingMemoryListener listener =
      new WorkingMemoryListener() {
        @Override
        public void stagedDiscarded(
            MemoryScope session, Discard reason, List<MemoryRecord> discarded) {
          heard.add(new Heard(session, reason, discarded.stream().map(MemoryRecord::id).toList()));
        }
      };

  private MemoryStore longTerm;
  private WorkingMemorySessions sessions;

  @BeforeEach
  void setUp() {
    longTerm = newLongTerm();
    sessions = new WorkingMemorySessions(new InMemoryDocumentStore(clock::get), longTerm, listener);
  }

  @AfterEach
  void tearDown() {
    longTerm.close();
  }

  private MemoryStore newLongTerm() {
    var store =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(3),
            null,
            RetrievalSettings.defaults().semanticOnly());
    store.admissionJournal(AdmissionJournal.inMemory(lines));
    return store;
  }

  private static MemoryRecord candidate(MemoryScope scope, String id, String content) {
    return MemoryRecord.create(id, scope, MemoryType.SEMANTIC, content, Map.of(), T0);
  }

  /** A session idle-expiring after {@link #TTL} with two staged candidates. */
  private static WorkingMemory bare(MemoryScope scope) {
    return new WorkingMemory(
        scope,
        List.of(),
        Optional.empty(),
        List.of(),
        Map.of(),
        WorkingMemory.DEFAULT_MAX_TOKENS,
        TTL,
        T0,
        T0);
  }

  private static WorkingMemory sessionWithTwoStaged(MemoryScope scope) {
    return new WorkingMemory(
        scope,
        List.of(),
        Optional.empty(),
        List.of(
            candidate(scope, "x-a", "Jordan is moving to Lisbon."),
            candidate(scope, "x-b", "Jordan's build uses Gradle.")),
        Map.of(),
        WorkingMemory.DEFAULT_MAX_TOKENS,
        TTL,
        T0,
        T0);
  }

  private List<AdmissionJournal.Entry> retired() {
    return lines.stream().filter(l -> l.outcome() == Outcome.RETIRED).toList();
  }

  // --- expiry -----------------------------------------------------------------

  @Test
  void anExpiredSessionJournalsTellsTheListenerAndCountsItsStagedMemories() {
    sessions.save(sessionWithTwoStaged(SESSION));
    var later = T0.plusSeconds(1);
    clock.set(later);

    assertThat(sessions.get(SESSION, later)).isEmpty();

    assertThat(retired())
        .extracting(AdmissionJournal.Entry::recordId)
        .containsExactly("x-a", "x-b");
    for (var line : retired()) {
      assertThat(line.scope()).isEqualTo(SEGMENT.segmentKey());
      assertThat(line.at()).isEqualTo(later);
      assertThat(line.detail()).contains("session s-1").contains("expired").contains("2 staged");
    }
    assertThat(heard).containsExactly(new Heard(SESSION, Discard.EXPIRED, List.of("x-a", "x-b")));
    var discards = sessions.discards();
    assertThat(discards.sessionsExpired()).isEqualTo(1);
    assertThat(discards.stagedExpired()).isEqualTo(2);
    // Discard: nothing staged reached long-term memory.
    assertThat(longTerm.records(SEGMENT)).isEmpty();
  }

  @Test
  void anExpiryIsReportedOnceNotOnEveryLaterRead() {
    sessions.save(sessionWithTwoStaged(SESSION));
    var later = T0.plusSeconds(1);
    clock.set(later);

    sessions.get(SESSION, later);
    sessions.get(SESSION, later.plusSeconds(1));
    sessions.exists(SESSION, later.plusSeconds(2));

    assertThat(retired()).hasSize(2);
    assertThat(heard).hasSize(1);
    assertThat(sessions.discards().stagedExpired()).isEqualTo(2);
  }

  @Test
  void anAbandonedSessionNobodyReadsAgainIsFoundByTheSweep() {
    sessions.save(sessionWithTwoStaged(SESSION));
    sessions.save(sessionWithTwoStaged(MemoryScope.of("globex", "kim").withSession("s-9")));
    var later = T0.plusSeconds(1);
    clock.set(later);

    var sweep = sessions.expireIdle(SEGMENT, later);

    assertThat(sweep.sessions()).isEqualTo(1);
    assertThat(sweep.staged()).isEqualTo(2);
    assertThat(retired()).extracting(AdmissionJournal.Entry::recordId).hasSize(2);
    assertThat(heard).extracting(Heard::session).containsExactly(SESSION);

    // The store-wide sweep finds the other segment's abandoned session too.
    var everywhere = sessions.expireIdle(later);
    assertThat(everywhere.sessions()).isEqualTo(1);
    assertThat(sessions.discards().sessionsExpired()).isEqualTo(2);
    assertThat(sessions.discards().stagedExpired()).isEqualTo(4);
  }

  @Test
  void theSweepLeavesALiveSessionAlone() {
    sessions.save(sessionWithTwoStaged(SESSION));

    var sweep = sessions.expireIdle(SEGMENT, T0.plusMillis(100));

    assertThat(sweep.sessions()).isZero();
    assertThat(sessions.get(SESSION, T0.plusMillis(100))).isPresent();
    assertThat(retired()).isEmpty();
    assertThat(heard).isEmpty();
  }

  @Test
  void anExpiredSessionWithNothingStagedIsCountedButWritesNoLine() {
    sessions.save(WorkingMemory.create(SESSION, T0));
    var later = T0.plus(WorkingMemory.DEFAULT_TTL).plusSeconds(1);
    clock.set(later);

    assertThat(sessions.get(SESSION, later)).isEmpty();

    assertThat(lines).isEmpty();
    assertThat(heard).isEmpty();
    assertThat(sessions.discards().sessionsExpired()).isEqualTo(1);
    assertThat(sessions.discards().stagedExpired()).isZero();
  }

  @Test
  void anAppendAfterExpiryReportsTheOldStagingAreaBeforeStartingAFreshSession() {
    sessions.save(sessionWithTwoStaged(SESSION));
    var later = T0.plusSeconds(1);
    clock.set(later);

    var fresh =
        sessions.append(
            SESSION,
            com.integrallis.memory.api.model.MemoryMessage.user("back again", later),
            later,
            com.integrallis.memory.api.provenance.Trust.REPORTED);

    assertThat(fresh.staged()).isEmpty();
    assertThat(retired()).hasSize(2);
    assertThat(heard).extracting(Heard::reason).containsExactly(Discard.EXPIRED);
  }

  @Test
  void anExpiredSessionInADurableStoreIsStillReportedAfterARestart(@TempDir Path directory) {
    var log = directory.resolve("sessions.log");
    var first = new WorkingMemorySessions(new FileDocumentStore(log, clock::get), longTerm);
    first.save(sessionWithTwoStaged(SESSION));
    first.close();

    var later = T0.plusSeconds(1);
    clock.set(later);
    var reopened =
        new WorkingMemorySessions(new FileDocumentStore(log, clock::get), longTerm, listener);

    assertThat(reopened.expireIdle(later).staged()).isEqualTo(2);
    assertThat(retired()).extracting(AdmissionJournal.Entry::recordId).hasSize(2);
    reopened.close();
  }

  @Test
  void theListenerAndTheCountWorkWithNoJournalInstalled() {
    longTerm.admissionJournal(null);
    sessions.save(sessionWithTwoStaged(SESSION));
    var later = T0.plusSeconds(1);
    clock.set(later);

    sessions.get(SESSION, later);

    assertThat(lines).isEmpty();
    assertThat(heard).hasSize(1);
    assertThat(sessions.discards().stagedExpired()).isEqualTo(2);
  }

  // --- clear --------------------------------------------------------------------

  @Test
  void clearingASessionJournalsTheStagedMemoriesItDiscards() {
    sessions.save(sessionWithTwoStaged(SESSION));

    sessions.delete(SESSION, T0.plusMillis(100));

    assertThat(retired())
        .extracting(AdmissionJournal.Entry::recordId)
        .containsExactly("x-a", "x-b");
    assertThat(retired().getFirst().detail()).contains("session s-1").contains("cleared");
    assertThat(heard).containsExactly(new Heard(SESSION, Discard.CLEARED, List.of("x-a", "x-b")));
    assertThat(sessions.discards().stagedCleared()).isEqualTo(2);
    assertThat(sessions.discards().stagedExpired()).isZero();
  }

  @Test
  void clearingAnAlreadyExpiredSessionReportsItAsExpired() {
    sessions.save(sessionWithTwoStaged(SESSION));

    sessions.delete(SESSION, T0.plusSeconds(1));

    assertThat(heard).extracting(Heard::reason).containsExactly(Discard.EXPIRED);
    assertThat(sessions.discards().stagedExpired()).isEqualTo(2);
    assertThat(sessions.discards().stagedCleared()).isZero();
  }

  // --- overwrite ---------------------------------------------------------------

  @Test
  void aSaveThatDropsStagedMemoriesJournalsOnlyTheOnesItDropped() {
    var original = sessionWithTwoStaged(SESSION);
    sessions.save(original);

    // A whole-session replacement, as a framework's history store writes it: x-b survives, x-a
    // does not.
    var replacement =
        WorkingMemory.create(SESSION, T0.plusMillis(100))
            .stage(original.staged().get(1))
            .touched(T0.plusMillis(100));
    sessions.save(replacement);

    assertThat(retired()).extracting(AdmissionJournal.Entry::recordId).containsExactly("x-a");
    assertThat(retired().getFirst().detail()).contains("overwritten");
    assertThat(heard).containsExactly(new Heard(SESSION, Discard.OVERWRITTEN, List.of("x-a")));
    assertThat(sessions.discards().stagedOverwritten()).isEqualTo(1);
  }

  @Test
  void aSaveOverAnExpiredSessionReportsTheOldStagingAreaAsExpired() {
    sessions.save(sessionWithTwoStaged(SESSION));
    var later = T0.plusSeconds(1);

    sessions.save(WorkingMemory.create(SESSION, later));

    assertThat(heard).extracting(Heard::reason).containsExactly(Discard.EXPIRED);
    assertThat(sessions.discards().sessionsExpired()).isEqualTo(1);
    assertThat(sessions.discards().stagedExpired()).isEqualTo(2);
  }

  // --- replacing the transcript keeps the staging area ----------------------------

  @Test
  void replacingTheMessagesKeepsTheStagingAreaSummaryAndDataAndDiscardsNothing() {
    var at = T0.plusMillis(100);
    sessions.save(
        sessionWithTwoStaged(SESSION)
            .append(MemoryMessage.user("I moved to Lisbon.", T0))
            .withSummary("Jordan relocated.")
            .withData("locale", "pt-PT"));

    var stored =
        sessions.replaceMessages(
            SESSION,
            List.of(MemoryMessage.user("Book me to Porto.", at)),
            at,
            turns -> {},
            com.integrallis.memory.api.provenance.Trust.REPORTED,
            m -> java.util.Map.of());

    assertThat(stored.messages())
        .extracting(MemoryMessage::content)
        .containsExactly("Book me to Porto.");
    assertThat(stored.staged()).extracting(MemoryRecord::id).containsExactly("x-a", "x-b");
    assertThat(stored.summary()).contains("Jordan relocated.");
    assertThat(stored.data()).containsEntry("locale", "pt-PT");
    assertThat(stored.ttl()).isEqualTo(TTL);
    assertThat(stored.createdAt()).isEqualTo(T0);
    assertThat(stored.lastAccessedAt()).isEqualTo(at);
    assertThat(sessions.get(SESSION, at)).contains(stored);
    assertThat(heard).isEmpty();
    assertThat(retired()).isEmpty();
    assertThat(sessions.discards())
        .isEqualTo(new WorkingMemorySessions.Discards(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0));
  }

  @Test
  void aMessageStillInTheWindowKeepsItsConsumedMarkAndTimestamp() {
    var consumed = MemoryMessage.user("I moved to Lisbon.", T0).markPersisted(T0);
    sessions.save(sessionWithTwoStaged(SESSION).append(consumed));
    var at = T0.plusMillis(100);

    var stored =
        sessions.replaceMessages(
            SESSION,
            List.of(
                MemoryMessage.user("I moved to Lisbon.", at),
                MemoryMessage.user("I moved to Lisbon.", at)),
            at,
            turns -> {},
            com.integrallis.memory.api.provenance.Trust.REPORTED,
            m -> java.util.Map.of());

    // Matched one for one: the first copy is the stored, consumed turn; the second is new.
    assertThat(stored.messages().get(0)).isEqualTo(consumed);
    assertThat(stored.messages().get(1).isPersisted()).isFalse();
    assertThat(stored.messages().get(1).createdAt()).isEqualTo(at);
    assertThat(stored.unpersistedMessages()).hasSize(1);
  }

  @Test
  void replacingTheMessagesOfAnExpiredSessionReportsItAsExpiredAndStartsAfresh() {
    sessions.save(sessionWithTwoStaged(SESSION));
    var later = T0.plusSeconds(1);
    clock.set(later);

    var stored =
        sessions.replaceMessages(
            SESSION,
            List.of(MemoryMessage.user("Hello again.", later)),
            later,
            turns -> {},
            com.integrallis.memory.api.provenance.Trust.REPORTED,
            m -> java.util.Map.of());

    assertThat(stored.staged()).isEmpty();
    assertThat(stored.createdAt()).isEqualTo(later);
    assertThat(heard).extracting(Heard::reason).containsExactly(Discard.EXPIRED);
    assertThat(sessions.discards().stagedOverwritten()).isZero();
  }

  // --- promotion is accounted for by admission -----------------------------------

  @Test
  void promotionEmptiesTheStagingAreaWithoutADiscard() {
    sessions.save(sessionWithTwoStaged(SESSION));

    sessions.promote(
        SESSION,
        EMBEDDER,
        AdmissionSettings.defaults(),
        d -> {},
        T0.plusMillis(100),
        true,
        com.integrallis.memory.api.provenance.WriteAuthority.AGENT,
        com.integrallis.memory.api.provenance.Trust.REPORTED,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"),
        java.util.Map.of());

    assertThat(retired()).isEmpty();
    // Admission journalled each candidate on its own path; none of them is a discard.
    assertThat(lines).extracting(AdmissionJournal.Entry::recordId).contains("x-a", "x-b");
    assertThat(heard).isEmpty();
    assertThat(sessions.discards())
        .isEqualTo(new WorkingMemorySessions.Discards(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0));
  }

  /**
   * #349: an adapter that keeps something derived from a session is told when the session leaves,
   * whether it held staged memories or not: deleted, expired, erased with its segment. Overwriting
   * or failing a turn leaves the session in place and tells nobody.
   */
  @Test
  void everySessionThatLeavesIsAnnouncedOnce() {
    var gone = Collections.synchronizedList(new ArrayList<MemoryScope>());
    sessions.onSessionGone(gone::add);
    sessions.onSessionGone(
        scope -> {
          throw new IllegalStateException("a failing callback stops nothing");
        });
    var deleted = SEGMENT.withSession("deleted");
    var expired = SEGMENT.withSession("expired");
    var erased = SEGMENT.withSession("erased");
    sessions.save(bare(deleted));
    sessions.save(sessionWithTwoStaged(expired));
    sessions.save(bare(erased));

    sessions.delete(deleted, T0);
    assertThat(gone).containsExactly(deleted);

    sessions.save(sessionWithTwoStaged(expired));
    assertThat(gone).containsExactly(deleted);

    var later = T0.plusSeconds(1);
    clock.set(later);
    sessions.get(expired, later);
    sessions.get(expired, later.plusSeconds(1));
    assertThat(gone).containsExactly(deleted, expired);

    sessions.eraseRestored(SEGMENT, 1);
    assertThat(gone).contains(erased).doesNotHaveDuplicates();
  }

  /**
   * #349: a session's attachments are kept once per content and leave with it, deleted, expired or
   * erased; another session's stay until it leaves.
   */
  @Test
  void attachmentsLeaveWithTheirSession() {
    var deleted = SEGMENT.withSession("deleted");
    var expired = SEGMENT.withSession("expired");
    var erased = SEGMENT.withSession("erased");
    var other = MemoryScope.of("acme", "riley").withSession("kept");
    for (var session : List.of(deleted, expired, erased, other)) {
      sessions.save(bare(session));
    }
    var id = sessions.putAttachment(deleted, "big data");
    assertThat(sessions.putAttachment(deleted, "big data")).isEqualTo(id);
    for (var session : List.of(expired, erased, other)) {
      assertThat(sessions.putAttachment(session, "big data")).isEqualTo(id);
    }

    sessions.delete(deleted, T0);
    assertThat(sessions.attachment(deleted, id)).isEmpty();
    assertThat(sessions.attachment(expired, id)).contains("big data");

    var later = T0.plusSeconds(1);
    clock.set(later);
    sessions.get(expired, later);
    assertThat(sessions.attachment(expired, id)).isEmpty();

    sessions.eraseRestored(SEGMENT, 1);
    assertThat(sessions.attachment(erased, id)).isEmpty();
    assertThat(sessions.attachment(other, id)).contains("big data");
  }
}
