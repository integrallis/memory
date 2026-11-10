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
    sessions.append(SESSION, failed, T0);

    assertThat(sessions.markTurnFailed(SESSION, failed, T0)).isTrue();
    sessions.append(SESSION, MemoryMessage.user("I prefer window seats.", T1), T1);
    sessions.append(SESSION, MemoryMessage.assistant("Noted.", T1), T1);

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
    sessions.append(SESSION, MemoryMessage.user("Where do I live?", T0), T0);
    sessions.append(SESSION, MemoryMessage.assistant("Lisbon.", T0), T0);
    sessions.append(SESSION, failed, T1);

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
    sessions.append(SESSION, MemoryMessage.user("I prefer window seats.", T0), T0);
    sessions.append(SESSION, MemoryMessage.assistant("Noted.", T0), T0);
    var failed = MemoryMessage.user("I moved to Lisbon.", T1);
    sessions.append(SESSION, failed, T1);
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
    sessions.append(SESSION, MemoryMessage.user("I prefer window seats.", T0), T0);
    extract(T0);
    var failed = MemoryMessage.user("I moved to Lisbon.", T1);
    sessions.append(SESSION, failed, T1);
    extract(T1);

    sessions.markTurnFailed(SESSION, failed, T2);

    assertThat(staged()).containsExactly("I prefer window seats.");
    assertThat(discarded).containsExactly("FAILED_TURN I moved to Lisbon.");
  }

  @Test
  void theMarkerThatNamesAPassesTurnsNeverReachesLongTermMemory() {
    sessions.append(SESSION, MemoryMessage.user("I prefer window seats.", T0), T0);
    extract(T0);
    var staged = sessions.get(SESSION, T0).orElseThrow().staged().getFirst();
    assertThat(staged.metadata()).containsKey(WorkingMemorySessions.EXTRACTED_FROM);

    sessions.promote(
        SESSION, EMBEDDER, AdmissionSettings.defaults(), MemoryGovernor.none(), T0, true);

    assertThat(engine.get(SESSION.segment(), staged.id()).orElseThrow().metadata())
        .doesNotContainKey(WorkingMemorySessions.EXTRACTED_FROM);
  }

  @Test
  void aTurnThatIsNoLongerThereIsReportedNotFound() {
    var failed = MemoryMessage.user("I moved to Lisbon.", T0);

    assertThat(sessions.markTurnFailed(SESSION, failed, T0)).isFalse();
    sessions.append(SESSION, failed, T0);
    sessions.delete(SESSION, T0);
    assertThat(sessions.markTurnFailed(SESSION, failed, T0)).isFalse();
  }

  /** A turn written marked failed is unmarked in place when its exchange completes after all. */
  @Test
  void aCompletedExchangeUnmarksItsQuestionInPlace() {
    var question = MemoryMessage.user("first", T0);
    sessions.append(SESSION, question.markFailed(), T0);
    sessions.append(SESSION, MemoryMessage.user("second", T1).markFailed(), T1);

    sessions.recordExchange(SESSION, question, MemoryMessage.assistant("one", T2), T2);

    assertThat(transcript()).containsExactly("USER first", "USER [failed] second", "ASSISTANT one");
  }

  @Test
  void anExchangeWithNoMarkedCopyAppendsBothTurns() {
    sessions.recordExchange(
        SESSION, MemoryMessage.user("Hi.", T0), MemoryMessage.assistant("Hello.", T0), T0);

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
    sessions.append(SESSION, MemoryMessage.user("Hi.", T0), T0);
    sessions.append(SESSION, MemoryMessage.assistant("Hello.", T0), T0);
    sessions.append(SESSION, MemoryMessage.user("I moved to Lisbon.", T1).markFailed(), T1);

    var window = new ArrayList<>(sessions.get(SESSION, T1).orElseThrow().contextMessages());
    window.add(MemoryMessage.user("Book me to Porto.", T2));
    window.add(MemoryMessage.assistant("Booked.", T2));
    sessions.replaceMessages(SESSION, window, T2);

    assertThat(transcript())
        .containsExactly(
            "USER Hi.",
            "ASSISTANT Hello.",
            "USER [failed] I moved to Lisbon.",
            "USER Book me to Porto.",
            "ASSISTANT Booked.");
  }

  /**
   * #349: a history window never carries a failed turn, so a message in it with a failed turn's
   * words is the question asked again, a new turn. Matching it to the failed copy (#302's role and
   * content matching) would keep the new question marked failed, out of every later window.
   */
  @Test
  void aWindowAskingAFailedQuestionAgainCarriesANewTurnNotTheFailedOne() {
    sessions.append(SESSION, MemoryMessage.user("I moved to Lisbon.", T1).markFailed(), T1);

    var window = new ArrayList<>(sessions.get(SESSION, T1).orElseThrow().contextMessages());
    window.add(MemoryMessage.user("I moved to Lisbon.", T2));
    sessions.replaceMessages(SESSION, window, T2);

    assertThat(transcript())
        .containsExactly("USER [failed] I moved to Lisbon.", "USER I moved to Lisbon.");
    assertThat(sessions.get(SESSION, T2).orElseThrow().contextMessages())
        .extracting(MemoryMessage::content)
        .containsExactly("I moved to Lisbon.");
  }

  /**
   * #349 review: a window is the stored conversation's tail plus what was added, so it is aligned
   * with the tail. A trailing question with the words of an older one is a new turn, not that older
   * one found again further back.
   */
  @Test
  void aRepeatedQuestionAtTheEndOfAWindowIsANewTurnNotAnOlderCopy() {
    sessions.append(SESSION, MemoryMessage.user("continue", T0), T0);
    sessions.append(SESSION, MemoryMessage.assistant("one", T0), T0);
    sessions.append(SESSION, MemoryMessage.user("continue", T1), T1);
    sessions.append(SESSION, MemoryMessage.assistant("two", T1), T1);

    var window = new ArrayList<>(sessions.get(SESSION, T2).orElseThrow().contextMessages());
    window.removeFirst();
    window.add(MemoryMessage.user("continue", T2));
    var saved = sessions.replaceMessages(SESSION, window, T2);

    assertThat(saved.contextMessages())
        .extracting(m -> m.content() + "@" + m.createdAt().getEpochSecond() % 10)
        .containsExactly("one@0", "continue@1", "two@1", "continue@2");
  }

  /**
   * A system message kept first while older turns leave the window: failed turns stay after it, in
   * their own order, wherever the turns between them went.
   */
  @Test
  void failedTurnsStayAfterAKeptSystemMessageInTheirOwnOrder() {
    sessions.append(SESSION, MemoryMessage.of(MemoryMessage.Role.SYSTEM, "S", T0), T0);
    sessions.append(SESSION, MemoryMessage.user("F0", T0).markFailed(), T0);
    sessions.append(SESSION, MemoryMessage.user("U1", T1), T1);
    sessions.append(SESSION, MemoryMessage.assistant("A1", T1), T1);
    sessions.append(SESSION, MemoryMessage.user("F1", T1).markFailed(), T1);
    sessions.append(SESSION, MemoryMessage.user("U2", T2), T2);
    sessions.append(SESSION, MemoryMessage.assistant("A2", T2), T2);

    var context = sessions.get(SESSION, T2).orElseThrow().contextMessages();
    var window = new ArrayList<MemoryMessage>();
    window.add(context.get(0));
    window.add(context.get(3));
    window.add(context.get(4));
    window.add(MemoryMessage.user("U3", T3));
    sessions.replaceMessages(SESSION, window, T3);

    assertThat(transcript())
        .containsExactly(
            "SYSTEM S",
            "USER [failed] F0",
            "USER [failed] F1",
            "USER U2",
            "ASSISTANT A2",
            "USER U3");
  }

  /** Turns written in one instant keep their order: a failed turn goes back where it was. */
  @Test
  void aFailedTurnKeepsItsPlaceAmongTurnsWrittenInTheSameInstant() {
    sessions.append(SESSION, MemoryMessage.user("Hi.", T1), T1);
    sessions.append(SESSION, MemoryMessage.assistant("Hello.", T1), T1);
    sessions.append(SESSION, MemoryMessage.user("I moved to Lisbon.", T1).markFailed(), T1);

    var window = new ArrayList<>(sessions.get(SESSION, T1).orElseThrow().contextMessages());
    window.add(MemoryMessage.user("I moved to Lisbon.", T1));
    window.add(MemoryMessage.assistant("Noted.", T1));
    sessions.replaceMessages(SESSION, window, T1);
    window.removeFirst();
    window.removeFirst();
    sessions.replaceMessages(SESSION, window, T1);

    assertThat(transcript())
        .containsExactly(
            "USER [failed] I moved to Lisbon.", "USER I moved to Lisbon.", "ASSISTANT Noted.");
  }

  /**
   * #349 (mutant M7): a save that brings a new system message is a framework putting that message
   * first, not adding a question, so a claim that its last message is new is ignored: the question
   * already stored stays the stored turn.
   */
  @Test
  void aSaveBringingANewSystemMessageIgnoresTheClaimThatItsLastMessageIsNew() {
    sessions.append(
        SESSION, MemoryMessage.of(MemoryMessage.Role.SYSTEM, "Today is Monday.", T1), T1);
    sessions.append(SESSION, MemoryMessage.user("continue", T1), T1);

    var window =
        List.of(
            MemoryMessage.of(MemoryMessage.Role.SYSTEM, "Today is Tuesday.", T2),
            MemoryMessage.user("continue", T2));
    var saved = sessions.replaceMessages(SESSION, window, T2, true);

    assertThat(saved.contextMessages().getLast().createdAt()).isEqualTo(T1);
  }

  /**
   * #349 (mutant M10): a stored tool turn comes back to the framework as an assistant message with
   * its text; saved back, it is the stored turn, consumed mark and role kept, not a new one offered
   * to extraction again.
   */
  @Test
  void aToolTurnHandedBackAsAnAssistantMessageIsTheStoredTurn() {
    sessions.append(SESSION, MemoryMessage.user("What's the weather?", T1), T1);
    sessions.append(SESSION, MemoryMessage.of(MemoryMessage.Role.TOOL, "weather: sunny", T1), T1);
    extract(T1);

    sessions.replaceMessages(
        SESSION,
        List.of(
            MemoryMessage.user("What's the weather?", T2),
            MemoryMessage.assistant("weather: sunny", T2),
            MemoryMessage.user("Thanks.", T2)),
        T2);

    assertThat(transcript())
        .containsExactly("USER What's the weather?", "TOOL weather: sunny", "USER Thanks.");
    assertThat(extract(T2)).containsExactly("Thanks.");
  }
}
