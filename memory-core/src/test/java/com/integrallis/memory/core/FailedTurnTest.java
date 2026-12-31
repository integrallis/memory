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
import com.integrallis.memory.api.extraction.ExtractedMemory;
import com.integrallis.memory.api.extraction.WorkingMemoryListener;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.inference.Summarizer;
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.WorkingMemory;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.core.codec.WorkingMemoryCodec;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * #296 at the working-memory layer: a user turn whose model call failed is kept marked failed; a
 * turn marked failed is in the transcript but out of everything that reads the transcript as
 * conversation; and nothing extracted from it survives.
 */
class FailedTurnTest {

  private static final MemoryScope SESSION = MemoryScope.of("acme", "jordan").withSession("s-1");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant T1 = T0.plusSeconds(1);
  private static final Instant T2 = T0.plusSeconds(2);
  private static final Instant T3 = T0.plusSeconds(3);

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

  private final MemoryStore engine =
      new MemoryStore(
          new InMemoryDocumentStore(),
          new BruteForceVectorIndex(4),
          new Bm25TextIndex(),
          RetrievalSettings.defaults());
  private final List<String> discarded = new CopyOnWriteArrayList<>();
  private final WorkingMemorySessions sessions =
      new WorkingMemorySessions(
          new InMemoryDocumentStore(),
          engine,
          new WorkingMemoryListener() {
            @Override
            public void stagedDiscarded(
                MemoryScope session,
                WorkingMemoryListener.Discard reason,
                List<MemoryRecord> gone) {
              gone.forEach(record -> discarded.add(reason + " " + record.content()));
            }
          });

  @AfterEach
  void tearDown() {
    engine.close();
  }

  private List<String> transcript() {
    return sessions
        .get(SESSION, T3)
        .map(s -> s.messages().stream().map(FailedTurnTest::line).toList())
        .orElse(List.of());
  }

  private List<String> staged() {
    return sessions
        .get(SESSION, T3)
        .map(s -> s.staged().stream().map(MemoryRecord::content).toList())
        .orElse(List.of());
  }

  private static String line(MemoryMessage m) {
    return m.role() + (m.isFailed() ? " [failed] " : " ") + m.content();
  }

  /** One extraction pass in which every user turn is a memory; answers with what it was offered. */
  private List<String> extract(Instant at) {
    var offered = new ArrayList<String>();
    sessions.extractAndStage(
        SESSION,
        (messages, now) -> {
          messages.forEach(m -> offered.add(m.content()));
          return messages.stream()
              .filter(m -> m.role() == MemoryMessage.Role.USER)
              .map(m -> ExtractedMemory.semantic(m.content()))
              .toList();
        },
        at);
    return offered;
  }

  @Test
  void markingKeepsTheTurnMarkedAndOutOfExtractionAndContext() {
    var failed = MemoryMessage.user("I moved to Lisbon.", T0);
    sessions.append(SESSION, failed, T0, com.integrallis.memory.api.provenance.Trust.REPORTED);

    assertThat(sessions.markTurnFailed(SESSION, failed, T0)).isTrue();
    sessions.append(
        SESSION,
        MemoryMessage.user("I prefer window seats.", T1),
        T1,
        com.integrallis.memory.api.provenance.Trust.REPORTED);
    sessions.append(
        SESSION,
        MemoryMessage.assistant("Noted.", T1),
        T1,
        com.integrallis.memory.api.provenance.Trust.REPORTED);

    assertThat(transcript())
        .containsExactly(
            "USER [failed] I moved to Lisbon.", "USER I prefer window seats.", "ASSISTANT Noted.");
    assertThat(sessions.get(SESSION, T1).orElseThrow().contextMessages())
        .extracting(MemoryMessage::content)
        .containsExactly("I prefer window seats.", "Noted.");
    assertThat(extract(T1)).containsExactly("I prefer window seats.", "Noted.");
  }

  @Test
  void theSameWordsAskedEarlierAndAnsweredAreADifferentTurn() {
    var failed = MemoryMessage.user("Where do I live?", T1);
    sessions.append(
        SESSION,
        MemoryMessage.user("Where do I live?", T0),
        T0,
        com.integrallis.memory.api.provenance.Trust.REPORTED);
    sessions.append(
        SESSION,
        MemoryMessage.assistant("Lisbon.", T0),
        T0,
        com.integrallis.memory.api.provenance.Trust.REPORTED);
    sessions.append(SESSION, failed, T1, com.integrallis.memory.api.provenance.Trust.REPORTED);

    assertThat(sessions.markTurnFailed(SESSION, failed, T1)).isTrue();

    assertThat(transcript())
        .containsExactly(
            "USER Where do I live?", "ASSISTANT Lisbon.", "USER [failed] Where do I live?");
  }

  /**
   * (b) of the owner's #296 decision: an extraction pass that ran during the call and was offered
   * the turn leaves nothing behind. Every memory the pass staged is discarded as {@code
   * FAILED_TURN}, journalled and counted; the answered turns it consumed are offered again.
   */
  @Test
  void whatAPassStagedFromTheFailedTurnIsDiscardedAndItsOtherTurnsAreOfferedAgain() {
    sessions.append(
        SESSION,
        MemoryMessage.user("I prefer window seats.", T0),
        T0,
        com.integrallis.memory.api.provenance.Trust.REPORTED);
    sessions.append(
        SESSION,
        MemoryMessage.assistant("Noted.", T0),
        T0,
        com.integrallis.memory.api.provenance.Trust.REPORTED);
    var failed = MemoryMessage.user("I moved to Lisbon.", T1);
    sessions.append(SESSION, failed, T1, com.integrallis.memory.api.provenance.Trust.REPORTED);
    extract(T1);
    assertThat(staged()).containsExactly("I prefer window seats.", "I moved to Lisbon.");

    assertThat(sessions.markTurnFailed(SESSION, failed, T2)).isTrue();

    assertThat(staged()).isEmpty();
    assertThat(discarded)
        .containsExactly("FAILED_TURN I prefer window seats.", "FAILED_TURN I moved to Lisbon.");
    assertThat(sessions.discards().stagedFailedTurn()).isEqualTo(2);
    assertThat(transcript().getLast()).isEqualTo("USER [failed] I moved to Lisbon.");
    assertThat(extract(T3)).containsExactly("I prefer window seats.", "Noted.");
    assertThat(staged()).containsExactly("I prefer window seats.");
  }

  /**
   * A pass that never saw the failed turn is left alone: only what it could have fed is dropped.
   */
  @Test
  void anEarlierPassThatNeverSawTheTurnKeepsWhatItStaged() {
    sessions.append(
        SESSION,
        MemoryMessage.user("I prefer window seats.", T0),
        T0,
        com.integrallis.memory.api.provenance.Trust.REPORTED);
    extract(T0);
    var failed = MemoryMessage.user("I moved to Lisbon.", T1);
    sessions.append(SESSION, failed, T1, com.integrallis.memory.api.provenance.Trust.REPORTED);
    extract(T1);

    sessions.markTurnFailed(SESSION, failed, T2);

    assertThat(staged()).containsExactly("I prefer window seats.");
    assertThat(discarded).containsExactly("FAILED_TURN I moved to Lisbon.");
  }

  @Test
  void theMarkerThatNamesAPassesTurnsNeverReachesLongTermMemory() {
    sessions.append(
        SESSION,
        MemoryMessage.user("I prefer window seats.", T0),
        T0,
        com.integrallis.memory.api.provenance.Trust.REPORTED);
    extract(T0);
    var staged = sessions.get(SESSION, T0).orElseThrow().staged().getFirst();
    assertThat(staged.metadata()).containsKey(WorkingMemorySessions.EXTRACTED_FROM);

    sessions.promote(
        SESSION,
        EMBEDDER,
        AdmissionSettings.defaults(),
        MemoryGovernor.none(),
        T0,
        true,
        com.integrallis.memory.api.provenance.WriteAuthority.AGENT,
        com.integrallis.memory.api.provenance.Trust.REPORTED,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"),
        java.util.Map.of());

    assertThat(engine.get(SESSION.segment(), staged.id()).orElseThrow().metadata())
        .doesNotContainKey(WorkingMemorySessions.EXTRACTED_FROM);
  }

  @Test
  void aTurnThatIsNoLongerThereIsReportedNotFound() {
    var failed = MemoryMessage.user("I moved to Lisbon.", T0);

    assertThat(sessions.markTurnFailed(SESSION, failed, T0)).isFalse();
    sessions.append(SESSION, failed, T0, com.integrallis.memory.api.provenance.Trust.REPORTED);
    sessions.delete(SESSION, T0);
    assertThat(sessions.markTurnFailed(SESSION, failed, T0)).isFalse();
  }

  /** A turn written marked failed is unmarked in place when its exchange completes after all. */
  @Test
  void aCompletedExchangeUnmarksItsQuestionInPlace() {
    var question = MemoryMessage.user("first", T0);
    sessions.append(
        SESSION, question.markFailed(), T0, com.integrallis.memory.api.provenance.Trust.REPORTED);
    sessions.append(
        SESSION,
        MemoryMessage.user("second", T1).markFailed(),
        T1,
        com.integrallis.memory.api.provenance.Trust.REPORTED);

    sessions.recordExchange(
        SESSION,
        question,
        MemoryMessage.assistant("one", T2),
        T2,
        com.integrallis.memory.api.provenance.Trust.REPORTED,
        java.util.Map.of());

    assertThat(transcript()).containsExactly("USER first", "USER [failed] second", "ASSISTANT one");
  }

  @Test
  void anExchangeWithNoMarkedCopyAppendsBothTurns() {
    sessions.recordExchange(
        SESSION,
        MemoryMessage.user("Hi.", T0),
        MemoryMessage.assistant("Hello.", T0),
        T0,
        com.integrallis.memory.api.provenance.Trust.REPORTED,
        java.util.Map.of());

    assertThat(transcript()).containsExactly("USER Hi.", "ASSISTANT Hello.");
  }

  @Test
  void aSessionWithoutAFailedTurnEncodesExactlyAsBefore() {
    var memory = WorkingMemory.create(SESSION, T0).append(MemoryMessage.user("Hello.", T0));

    var encoded = WorkingMemoryCodec.encode(memory);

    // The first field is the format version: a build that predates the mark can still read it.
    assertThat(encoded).startsWith("2:v1");
    assertThat(WorkingMemoryCodec.decode(encoded)).isEqualTo(memory);
  }

  @Test
  void aFailedTurnSurvivesTheCodec() {
    var memory =
        WorkingMemory.create(SESSION, T0)
            .append(MemoryMessage.user("I moved to Lisbon.", T0).markFailed())
            .append(MemoryMessage.user("Hello.", T1).markPersisted(T2));

    var encoded = WorkingMemoryCodec.encode(memory);

    assertThat(encoded).startsWith("2:v2");
    var decoded = WorkingMemoryCodec.decode(encoded);
    assertThat(decoded).isEqualTo(memory);
    assertThat(decoded.messages().get(0).isFailed()).isTrue();
    assertThat(decoded.messages().get(1).isFailed()).isFalse();
  }

  @Test
  void aFailedTurnDoesNotHoldCompactionBackAndIsNotSummarized() {
    var summarized = new ArrayList<String>();
    Summarizer summarizer =
        (texts, instruction) -> {
          summarized.addAll(texts);
          return "summary";
        };
    var memory = WorkingMemory.create(SESSION, T0).withMaxTokens(10);
    memory = memory.append(MemoryMessage.user("unanswered " + "x".repeat(80), T0).markFailed());
    for (var i = 0; i < 4; i++) {
      memory = memory.append(MemoryMessage.user("turn " + i + " " + "y".repeat(80), T0));
    }
    sessions.save(memory.withMessagesPersisted(T0));

    assertThat(sessions.compact(SESSION, summarizer, 1, T0)).isEqualTo(4);

    assertThat(summarized).singleElement().asString().doesNotContain("unanswered");
  }

  /**
   * A framework that saves its history window never sends a failed turn back, because the window it
   * reads leaves it out; saving the window must not erase it from the transcript.
   */
  @Test
  void savingAHistoryWindowKeepsTheFailedTurnsItDoesNotCarry() {
    sessions.append(
        SESSION,
        MemoryMessage.user("Hi.", T0),
        T0,
        com.integrallis.memory.api.provenance.Trust.REPORTED);
    sessions.append(
        SESSION,
        MemoryMessage.assistant("Hello.", T0),
        T0,
        com.integrallis.memory.api.provenance.Trust.REPORTED);
    sessions.append(
        SESSION,
        MemoryMessage.user("I moved to Lisbon.", T1).markFailed(),
        T1,
        com.integrallis.memory.api.provenance.Trust.REPORTED);

    var window = new ArrayList<>(sessions.get(SESSION, T1).orElseThrow().contextMessages());
    window.add(MemoryMessage.user("Book me to Porto.", T2));
    window.add(MemoryMessage.assistant("Booked.", T2));
    sessions.replaceMessages(
        SESSION,
        window,
        T2,
        turns -> {},
        com.integrallis.memory.api.provenance.Trust.REPORTED,
        m -> java.util.Map.of());

    assertThat(transcript())
        .containsExactly(
            "USER Hi.",
            "ASSISTANT Hello.",
            "USER [failed] I moved to Lisbon.",
            "USER Book me to Porto.",
            "ASSISTANT Booked.");
  }

  // --- Hidden turns take the failed turns' path (#349, owner decision 2026-11-10) -------------

  private static WorkingMemory hiding(WorkingMemory memory, MemoryMessage turn) {
    return memory.withData(WorkingMemory.HIDDEN_PREFIX + turn.createdAt(), "1");
  }

  /**
   * A hidden turn stays in the transcript, for erasure and audit, and is out of context and
   * extraction; shown again (its mark removed) it is offered then.
   */
  @Test
  void aHiddenTurnStaysButIsOutOfExtractionAndContext() {
    var rejected = MemoryMessage.assistant("I think you live in Madrid.", T0.plusMillis(1));
    var memory =
        WorkingMemory.create(SESSION, T0)
            .append(MemoryMessage.user("I moved to Lisbon.", T0))
            .append(rejected)
            .append(MemoryMessage.user("I prefer window seats.", T1));
    sessions.save(hiding(memory, rejected));

    assertThat(transcript())
        .containsExactly(
            "USER I moved to Lisbon.",
            "ASSISTANT I think you live in Madrid.",
            "USER I prefer window seats.");
    var stored = sessions.get(SESSION, T1).orElseThrow();
    assertThat(stored.isHidden(stored.messages().get(1))).isTrue();
    assertThat(stored.contextMessages())
        .extracting(MemoryMessage::content)
        .containsExactly("I moved to Lisbon.", "I prefer window seats.");
    assertThat(extract(T1)).containsExactly("I moved to Lisbon.", "I prefer window seats.");
    assertThat(staged()).doesNotContain("I think you live in Madrid.");

    sessions.update(
        SESSION,
        T1,
        m -> {
          var data = new java.util.LinkedHashMap<>(m.data());
          data.remove(WorkingMemory.HIDDEN_PREFIX + rejected.createdAt());
          return new WorkingMemory(
              m.scope(),
              m.messages(),
              m.summary(),
              m.staged(),
              data,
              m.maxTokens(),
              m.ttl(),
              m.createdAt(),
              m.lastAccessedAt());
        });
    assertThat(extract(T1)).containsExactly("I think you live in Madrid.");
  }

  /** Compaction folds a hidden turn and leaves its content out of the summary. */
  @Test
  void aHiddenTurnDoesNotHoldCompactionBackAndIsNotSummarized() {
    var summarized = new ArrayList<String>();
    Summarizer summarizer =
        (texts, instruction) -> {
          summarized.addAll(texts);
          return "summary";
        };
    var hidden = MemoryMessage.assistant("rejected " + "x".repeat(80), T0);
    var memory = WorkingMemory.create(SESSION, T0).withMaxTokens(10).append(hidden);
    for (var i = 0; i < 4; i++) {
      memory = memory.append(MemoryMessage.user("turn " + i + " " + "y".repeat(80), T1));
    }
    var persisted =
        memory.withMessages(
            memory.messages().stream().map(m -> m == hidden ? m : m.markPersisted(T1)).toList());
    sessions.save(hiding(persisted, hidden));

    assertThat(sessions.compact(SESSION, summarizer, 1, T1)).isEqualTo(4);

    assertThat(summarized).singleElement().asString().doesNotContain("rejected");
  }

  // --- Turn ids and withdrawn turns (#349, round 4) ---------------------------------------

  /** Turns sharing a time get ids of their own, kept through the codec once not derivable. */
  @Test
  void turnsSharingATimeHaveIdsOfTheirOwnThatSurviveTheCodec() {
    var memory =
        WorkingMemory.create(SESSION, T0)
            .append(MemoryMessage.user("first", T0))
            .append(MemoryMessage.assistant("second", T0));
    assertThat(memory.messages()).extracting(MemoryMessage::id).doesNotHaveDuplicates();
    // Derivable ids are not written: the earlier format stays.
    assertThat(WorkingMemoryCodec.encode(memory)).startsWith("2:v1");

    var folded = memory.withMessages(memory.messages().subList(1, 2));
    var encoded = WorkingMemoryCodec.encode(folded);

    assertThat(encoded).startsWith("2:v3");
    assertThat(WorkingMemoryCodec.decode(encoded).messages().getFirst().id())
        .isEqualTo(folded.messages().getFirst().id());
  }

  /**
   * A withdrawn turn (an answer an output guardrail rejected) is hidden, and what a pass staged
   * from it is discarded as {@code HIDDEN_TURN}; the pass's other turns are offered again. A plain
   * hide (a cleared chat memory) leaves what was staged.
   */
  @Test
  void withdrawingAHiddenTurnDiscardsWhatWasStagedFromIt() {
    sessions.append(
        SESSION,
        MemoryMessage.user("Where do I live?", T0),
        T0,
        com.integrallis.memory.api.provenance.Trust.REPORTED);
    var answer = MemoryMessage.assistant("You live in Madrid.", T1);
    sessions.append(SESSION, answer, T1, com.integrallis.memory.api.provenance.Trust.REPORTED);
    extract(T1);
    var stored = sessions.get(SESSION, T1).orElseThrow().messages();
    assertThat(staged()).containsExactly("Where do I live?");

    sessions.hideTurns(SESSION, List.of(stored.get(0)), false, T1);
    assertThat(staged()).containsExactly("Where do I live?");

    assertThat(sessions.hideTurns(SESSION, List.of(stored.get(1)), true, T1)).isEqualTo(1);
    assertThat(staged()).isEmpty();
    assertThat(discarded).containsExactly("HIDDEN_TURN Where do I live?");
    assertThat(sessions.discards().stagedHiddenTurn()).isEqualTo(1);
    // The question was hidden by the plain hide; shown again, it is offered again.
    sessions.showTurn(SESSION, stored.get(0), T1);
    assertThat(extract(T1)).containsExactly("Where do I live?");
  }

  /**
   * A pass offered a turn that is hidden while its extractor runs stages nothing, and its other
   * turns stay unconsumed for the next pass, which is not offered the hidden one.
   */
  @Test
  void aPassOfferedATurnHiddenWhileItRanStagesNothing() {
    sessions.append(
        SESSION,
        MemoryMessage.user("Where do I live?", T0),
        T0,
        com.integrallis.memory.api.provenance.Trust.REPORTED);
    sessions.append(
        SESSION,
        MemoryMessage.assistant("You live in Madrid.", T1),
        T1,
        com.integrallis.memory.api.provenance.Trust.REPORTED);
    var answer = sessions.get(SESSION, T1).orElseThrow().messages().get(1);

    sessions.extractAndStage(
        SESSION,
        (messages, now) -> {
          sessions.hideTurns(SESSION, List.of(answer), true, now);
          return messages.stream().map(m -> ExtractedMemory.semantic(m.content())).toList();
        },
        T1);

    assertThat(staged()).isEmpty();
    assertThat(sessions.discards().stagedHiddenTurn()).isEqualTo(2);
    assertThat(extract(T1)).containsExactly("Where do I live?");
  }
}
