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

import com.integrallis.memory.api.inference.Summarizer;
import com.integrallis.memory.api.model.MemoryMessage;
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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * #296 at the working-memory layer: a user turn whose model call failed is either removed or kept
 * marked failed, and a turn marked failed is in the transcript but out of everything that reads the
 * transcript as conversation.
 */
class FailedTurnTest {

  private static final MemoryScope SESSION = MemoryScope.of("acme", "jordan").withSession("s-1");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant T1 = T0.plusSeconds(1);
  private static final Instant T2 = T0.plusSeconds(2);
  private static final Instant T3 = T0.plusSeconds(3);

  private final MemoryStore engine =
      new MemoryStore(
          new InMemoryDocumentStore(),
          new BruteForceVectorIndex(4),
          new Bm25TextIndex(),
          RetrievalSettings.defaults());
  private final WorkingMemorySessions sessions =
      new WorkingMemorySessions(new InMemoryDocumentStore(), engine);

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

  private static String line(MemoryMessage m) {
    return m.role() + (m.isFailed() ? " [failed] " : " ") + m.content();
  }

  @Test
  void rollingBackRemovesExactlyTheFailedTurn() {
    var earlier = MemoryMessage.user("Where do I live?", T0);
    var failed = MemoryMessage.user("Where do I live?", T1);
    sessions.append(SESSION, earlier, T0);
    sessions.append(SESSION, MemoryMessage.assistant("Lisbon.", T0), T0);
    sessions.append(SESSION, failed, T1);

    assertThat(sessions.settleFailedTurn(SESSION, failed, FailedTurnPolicy.ROLL_BACK, T1)).isTrue();

    // The same words asked earlier, and answered, are a different turn and stay.
    assertThat(transcript()).containsExactly("USER Where do I live?", "ASSISTANT Lisbon.");
  }

  @Test
  void markingKeepsTheTurnMarkedAndOutOfExtractionAndContext() {
    var failed = MemoryMessage.user("I moved to Lisbon.", T0);
    sessions.append(SESSION, failed, T0);

    assertThat(sessions.settleFailedTurn(SESSION, failed, FailedTurnPolicy.MARK_FAILED, T0))
        .isTrue();
    sessions.append(SESSION, MemoryMessage.user("I prefer window seats.", T1), T1);
    sessions.append(SESSION, MemoryMessage.assistant("Noted.", T1), T1);

    assertThat(transcript())
        .containsExactly(
            "USER [failed] I moved to Lisbon.", "USER I prefer window seats.", "ASSISTANT Noted.");
    var session = sessions.get(SESSION, T1).orElseThrow();
    assertThat(session.contextMessages())
        .extracting(MemoryMessage::content)
        .containsExactly("I prefer window seats.", "Noted.");
    var offered = new ArrayList<String>();
    sessions.extractAndStage(
        SESSION,
        (messages, now) -> {
          messages.forEach(m -> offered.add(m.content()));
          return List.of();
        },
        T1);
    assertThat(offered).containsExactly("I prefer window seats.", "Noted.");
  }

  @Test
  void aTurnExtractionConsumedDuringTheCallIsStillFound() {
    var failed = MemoryMessage.user("I moved to Lisbon.", T0);
    sessions.append(SESSION, failed, T0);
    sessions.extractAndStage(SESSION, (messages, now) -> List.of(), T0);
    assertThat(sessions.get(SESSION, T0).orElseThrow().messages().getFirst().isPersisted())
        .isTrue();

    assertThat(sessions.settleFailedTurn(SESSION, failed, FailedTurnPolicy.ROLL_BACK, T0)).isTrue();

    assertThat(transcript()).isEmpty();
  }

  @Test
  void aTurnThatIsNoLongerThereIsReportedNotFound() {
    var failed = MemoryMessage.user("I moved to Lisbon.", T0);

    assertThat(sessions.settleFailedTurn(SESSION, failed, FailedTurnPolicy.ROLL_BACK, T0))
        .isFalse();
    sessions.append(SESSION, failed, T0);
    sessions.delete(SESSION, T0);
    assertThat(sessions.settleFailedTurn(SESSION, failed, FailedTurnPolicy.MARK_FAILED, T0))
        .isFalse();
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
}
