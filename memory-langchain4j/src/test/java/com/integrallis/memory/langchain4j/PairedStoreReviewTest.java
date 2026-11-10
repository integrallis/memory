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
package com.integrallis.memory.langchain4j;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.extraction.ExtractedMemory;
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.core.WorkingMemorySessions;
import com.integrallis.memory.langchain4j.ConversationCaptureListener.Mode;
import com.integrallis.memory.langchain4j.PairedStoreWindowTest.ParkedModel;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.observability.api.event.AiServiceResponseReceivedEvent;
import dev.langchain4j.observability.api.listener.AiServiceResponseReceivedListener;
import dev.langchain4j.rag.content.Content;
import dev.langchain4j.rag.content.retriever.ContentRetriever;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.TokenStream;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * #349, second review of #354: whose turn an augmented question is, windows that are not the stored
 * conversation's tail, a run of equal questions, forgotten invocations, and the bounds.
 */
class PairedStoreReviewTest {

  private static final MemoryScope SESSION = MemoryScope.of("acme", "jordan").withSession("s1");
  private static final String ID = "acme/jordan/s1";
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");

  /** Moves a second on every reading, as a real clock moves between turns. */
  private static final class Ticking extends Clock {
    private final AtomicLong seconds = new AtomicLong();

    @Override
    public ZoneOffset getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return T0.plusSeconds(seconds.incrementAndGet());
    }
  }

  private final Clock clock = new Ticking();
  private final MemoryStore engine =
      new MemoryStore(
          new InMemoryDocumentStore(),
          new BruteForceVectorIndex(8),
          new Bm25TextIndex(),
          RetrievalSettings.defaults());
  private final WorkingMemorySessions sessions =
      new WorkingMemorySessions(new InMemoryDocumentStore(), engine);
  private final MemoryChatMemoryStore store =
      new MemoryChatMemoryStore(
          sessions, MemoryChatMemoryStore.defaultScopes("acme", "jordan"), clock, Runnable::run);

  private final Logger storeLog = Logger.getLogger(MemoryChatMemoryStore.class.getName());
  private final List<String> warnings = new ArrayList<>();
  private final Handler recorder =
      new Handler() {
        @Override
        public void publish(LogRecord record) {
          if (record.getLevel().intValue() >= Level.WARNING.intValue()) {
            warnings.add(record.getMessage());
          }
        }

        @Override
        public void flush() {}

        @Override
        public void close() {}
      };

  @BeforeEach
  void recordWarnings() {
    storeLog.addHandler(recorder);
  }

  @AfterEach
  void tearDown() {
    storeLog.removeHandler(recorder);
    engine.close();
  }

  interface StreamingAssistant {
    TokenStream chat(
        @MemoryId String conversation, @dev.langchain4j.service.UserMessage String text);
  }

  private ConversationCaptureListener paired(Mode mode) {
    return ConversationCaptureListener.builder()
        .pairedWith(store)
        .clock(clock)
        .executor(Runnable::run)
        .mode(mode)
        .build();
  }

  private MessageWindowChatMemory window(Object id, int max) {
    return MessageWindowChatMemory.builder().id(id).maxMessages(max).chatMemoryStore(store).build();
  }

  private static void started(TokenStream stream) {
    stream.onPartialResponse(token -> {}).onError(error -> {}).start();
  }

  private List<String> lines() {
    return sessions
        .get(SESSION, clock.instant())
        .map(
            s ->
                s.messages().stream()
                    .map(m -> m.role() + (m.isFailed() ? " [failed] " : " ") + m.content())
                    .toList())
        .orElse(List.of());
  }

  private List<String> userLines() {
    return lines().stream().filter(line -> line.startsWith("USER")).toList();
  }

  private List<Instant> createdAt() {
    return sessions.get(SESSION, clock.instant()).orElseThrow().messages().stream()
        .map(MemoryMessage::createdAt)
        .toList();
  }

  // --- 1. Whose question an augmented message is -----------------------------

  /**
   * A service with retrieval, storing the augmented message (1.6.0 always does; later lines with
   * {@code storeRetrievedContentInChatMemory}). The question that starts first is held in
   * retrieval, so the other one is saved first.
   */
  private StreamingAssistant augmenting(Mode mode, ParkedModel model, String held, Gate gate) {
    ContentRetriever retriever =
        query -> {
          if (query.text().equals(held)) {
            gate.arrived.countDown();
            try {
              assertThat(gate.release.await(10, TimeUnit.SECONDS)).isTrue();
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            }
          }
          return List.of(Content.from("Flights to Lisbon are available on Friday."));
        };
    var builder =
        AiServices.builder(StreamingAssistant.class)
            .streamingChatModel(model)
            .chatMemoryProvider(id -> window(id, 10))
            .contentRetriever(retriever)
            .registerListeners(paired(mode).listeners());
    try {
      builder
          .getClass()
          .getMethod("storeRetrievedContentInChatMemory", boolean.class)
          .invoke(builder, true);
    } catch (NoSuchMethodException absent) {
      // 1.6.0 stores the augmented message without being asked.
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(e);
    }
    return builder.build();
  }

  private static final class Gate {
    final CountDownLatch arrived = new CountDownLatch(1);
    final CountDownLatch release = new CountDownLatch(1);
  }

  /** Starts {@code held} (held in retrieval), then {@code other}, then lets {@code held} go on. */
  private void run(
      StreamingAssistant assistant, ParkedModel model, Gate gate, String held, String other)
      throws Exception {
    var first = Thread.ofVirtual().start(() -> started(assistant.chat(ID, held)));
    assertThat(gate.arrived.await(10, TimeUnit.SECONDS)).isTrue();
    started(assistant.chat(ID, other));
    gate.release.countDown();
    first.join(10_000);
    model.awaitAll();
  }

  /**
   * The review's probe: "book" is held in retrieval, "Shall we book it for Friday?" is saved first,
   * augmented. That turn contains "book" but begins with the other question: it is the longer
   * question's, and that question's failure marks it. No second copy is written.
   */
  @ParameterizedTest
  @MethodSource("com.integrallis.memory.langchain4j.FailedModelCallTest#modes")
  void anAugmentedTurnBelongsToTheQuestionItBeginsWithNotAnOlderOneItContains(Mode mode)
      throws Exception {
    var model = new ParkedModel(2);
    var gate = new Gate();
    var assistant = augmenting(mode, model, "book", gate);
    run(assistant, model, gate, "book", "Shall we book it for Friday?");

    model.containing("Shall we book it").onError(new IllegalStateException("model down"));

    assertThat(userLines()).hasSize(2);
    assertThat(userLines())
        .filteredOn(line -> line.startsWith("USER [failed] "))
        .singleElement()
        .asString()
        .startsWith("USER [failed] Shall we book it for Friday?");

    model.containing("book\n").onError(new IllegalStateException("model down"));

    assertThat(userLines()).hasSize(2).allMatch(line -> line.startsWith("USER [failed] "));
    assertThat(warnings).isEmpty();
  }

  /** Short questions ("ok", "yes") beside longer ones that contain them. */
  @ParameterizedTest
  @MethodSource("com.integrallis.memory.langchain4j.FailedModelCallTest#modes")
  void aShortQuestionDoesNotTakeTheTurnOfALongerOneThatContainsIt(Mode mode) throws Exception {
    var model = new ParkedModel(2);
    var gate = new Gate();
    var assistant = augmenting(mode, model, "ok", gate);
    run(assistant, model, gate, "ok", "ok, book the Lisbon flight");

    model.containing("ok, book").onError(new IllegalStateException("model down"));

    assertThat(userLines())
        .filteredOn(line -> line.startsWith("USER [failed] "))
        .singleElement()
        .asString()
        .startsWith("USER [failed] ok, book the Lisbon flight");
    assertThat(userLines()).hasSize(2);
  }

  @ParameterizedTest
  @MethodSource("com.integrallis.memory.langchain4j.FailedModelCallTest#modes")
  void aShortAnswerContainedMidSentenceDoesNotTakeTheLongerQuestionsTurn(Mode mode)
      throws Exception {
    var model = new ParkedModel(2);
    var gate = new Gate();
    var assistant = augmenting(mode, model, "yes", gate);
    run(assistant, model, gate, "yes", "Is the answer yes?");

    model.containing("Is the answer").onError(new IllegalStateException("model down"));

    assertThat(userLines())
        .filteredOn(line -> line.startsWith("USER [failed] "))
        .singleElement()
        .asString()
        .startsWith("USER [failed] Is the answer yes?");
    assertThat(userLines()).hasSize(2);
  }

  /** A streaming model that holds every call open, in the order the calls arrive. */
  private static final class Held implements dev.langchain4j.model.chat.StreamingChatModel {
    final java.util.List<dev.langchain4j.model.chat.response.StreamingChatResponseHandler>
        handlers = new java.util.concurrent.CopyOnWriteArrayList<>();
    final CountDownLatch arrivals;

    Held(int expected) {
      arrivals = new CountDownLatch(expected);
    }

    @Override
    public void doChat(
        ChatRequest request,
        dev.langchain4j.model.chat.response.StreamingChatResponseHandler handler) {
      handlers.add(handler);
      arrivals.countDown();
    }
  }

  /**
   * Two overlapping invocations asking the identical question, the first held in retrieval so both
   * are announced before either is saved. Their turns are given out first in, first out; one fails,
   * and exactly one turn is marked failed, with no copy written beside it.
   */
  @ParameterizedTest
  @MethodSource("com.integrallis.memory.langchain4j.FailedModelCallTest#modes")
  void overlappingIdenticalQuestionsLeaveExactlyOneTurnMarkedWhenOneFails(Mode mode)
      throws Exception {
    var model = new Held(2);
    var holding = new java.util.concurrent.atomic.AtomicBoolean(true);
    var gate = new Gate();
    ContentRetriever retriever =
        query -> {
          if (holding.compareAndSet(true, false)) {
            gate.arrived.countDown();
            try {
              assertThat(gate.release.await(10, TimeUnit.SECONDS)).isTrue();
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            }
          }
          return List.of();
        };
    var assistant =
        AiServices.builder(StreamingAssistant.class)
            .streamingChatModel(model)
            .chatMemoryProvider(id -> window(id, 10))
            .contentRetriever(retriever)
            .registerListeners(paired(mode).listeners())
            .build();

    var first = Thread.ofVirtual().start(() -> started(assistant.chat(ID, "continue")));
    assertThat(gate.arrived.await(10, TimeUnit.SECONDS)).isTrue();
    started(assistant.chat(ID, "continue"));
    gate.release.countDown();
    first.join(10_000);
    assertThat(model.arrivals.await(10, TimeUnit.SECONDS)).isTrue();

    model.handlers.getFirst().onError(new IllegalStateException("model down"));

    assertThat(userLines()).hasSize(2);
    assertThat(userLines()).filteredOn(line -> line.startsWith("USER [failed] ")).hasSize(1);
    assertThat(warnings).isEmpty();
  }

  // --- 2. Windows that are not the stored tail -------------------------------

  private final List<String> offered = new ArrayList<>();

  private List<String> extract() {
    offered.clear();
    sessions.extractAndStage(
        SESSION,
        (messages, now) -> {
          messages.forEach(m -> offered.add(m.role() + ":" + m.content()));
          return messages.stream()
              .map(m -> ExtractedMemory.semantic("fact about " + m.content()))
              .toList();
        },
        clock.instant());
    return List.copyOf(offered);
  }

  private int staged() {
    return sessions.get(SESSION, clock.instant()).orElseThrow().staged().size();
  }

  /**
   * A summarising chat memory folds the two oldest turns into one summary message and adds a
   * question. The turns still in the window keep their consumed mark: only the summary and the new
   * question are offered to extraction again (as before #351), not the whole window.
   */
  @Test
  void aSummarisingWindowReoffersOnlyWhatIsNew() {
    store.updateMessages(
        ID,
        List.of(
            UserMessage.from("my name is Ana"),
            AiMessage.from("hi Ana"),
            UserMessage.from("I live in Lisbon"),
            AiMessage.from("nice")));
    assertThat(extract()).hasSize(4);

    store.updateMessages(
        ID,
        List.of(
            AiMessage.from("Summary: user is Ana."),
            UserMessage.from("I live in Lisbon"),
            AiMessage.from("nice"),
            UserMessage.from("what's the weather")));

    assertThat(extract())
        .containsExactly("ASSISTANT:Summary: user is Ana.", "USER:what's the weather");
    assertThat(staged()).isEqualTo(6);
  }

  /**
   * Compaction folds the oldest turns between LangChain4j reading the window and saving it back
   * with a new question. The turns still stored keep their consumed mark.
   */
  @Test
  void compactionBetweenReadAndSaveReoffersOnlyWhatIsNoLongerStored() {
    store.updateMessages(
        ID,
        List.of(
            UserMessage.from("a1"),
            AiMessage.from("b1"),
            UserMessage.from("c1"),
            AiMessage.from("d1")));
    extract();
    sessions.update(SESSION, clock.instant(), wm -> wm.withMaxTokens(1));
    List<ChatMessage> read = new ArrayList<>(store.getMessages(ID));
    sessions.compact(SESSION, (texts, prompt) -> "summary", 2, clock.instant());
    read.add(UserMessage.from("e1"));
    store.updateMessages(ID, read);

    assertThat(extract()).contains("USER:e1").doesNotContain("USER:c1", "ASSISTANT:d1");
  }

  // --- 4. A run of equal questions -----------------------------------------

  /**
   * The review's probe D2: the stored conversation is two "continue"s and the window holds two, so
   * the window after adding a third "continue" equals the stored one by content. Paired, the
   * listener announced that question, so the save's last message is a new turn; its failure marks
   * it, and no second copy is written.
   */
  @ParameterizedTest
  @MethodSource("com.integrallis.memory.langchain4j.FailedModelCallTest#modes")
  void aNewQuestionEqualToARunOfEarlierOnesIsANewTurn(Mode mode) throws Exception {
    store.updateMessages(ID, List.of(UserMessage.from("continue")));
    store.updateMessages(ID, List.of(UserMessage.from("continue"), UserMessage.from("continue")));
    var model = new ParkedModel(1);
    var capture = paired(mode);
    var assistant =
        AiServices.builder(StreamingAssistant.class)
            .streamingChatModel(model)
            .chatMemoryProvider(id -> window(id, 2))
            .registerListeners(capture.listeners())
            .build();

    started(assistant.chat(ID, "continue"));
    model.awaitAll();
    model.containing("continue").onError(new IllegalStateException("model down"));

    assertThat(lines()).containsExactly("USER continue", "USER [failed] continue");
    assertThat(createdAt()).isSorted();
    assertThat(capture.failures()).isZero();
  }

  // --- 3. Forgotten invocations are counted and reported ---------------------

  /**
   * The review's probe E: seventeen invocations held open on one conversation. The seventeenth
   * pushes the first, still running, out of the pairing: that is counted on the store and the
   * listener, and reported in one warning naming the bound; three more add to the count without
   * repeating the warning.
   */
  @Test
  void forgettingARunningInvocationIsCountedAndWarnedOnce() throws Exception {
    var model = new ParkedModel(20);
    var capture = paired(Mode.PER_EVENT);
    var assistant =
        AiServices.builder(StreamingAssistant.class)
            .streamingChatModel(model)
            .chatMemoryProvider(id -> window(id, 40))
            .registerListeners(capture.listeners())
            .build();

    for (var i = 0; i < 17; i++) {
      started(assistant.chat(ID, "question " + i));
    }

    assertThat(store.forgottenInvocations()).isEqualTo(1);
    assertThat(capture.forgottenInvocations()).isEqualTo(1);
    assertThat(warnings)
        .filteredOn(w -> w.contains("forgot"))
        .singleElement()
        .asString()
        .contains(String.valueOf(StorePairing.PER_SESSION));

    for (var i = 17; i < 20; i++) {
      started(assistant.chat(ID, "question " + i));
    }
    model.awaitAll();

    assertThat(store.forgottenInvocations()).isEqualTo(4);
    assertThat(warnings).filteredOn(w -> w.contains("forgot")).hasSize(1);
  }

  // --- 5. Bounds that hold ---------------------------------------------------

  /** Unpaired per-event capture holds each running invocation's question; the map is bounded. */
  @Test
  void theListenersQuestionsAreBounded() throws Exception {
    var model = new ParkedModel(20);
    var capture =
        ConversationCaptureListener.builder()
            .sessions(sessions)
            .conversationScoped("acme", "jordan")
            .clock(clock)
            .executor(Runnable::run)
            .mode(Mode.PER_EVENT)
            .stateLimit(8)
            .build();
    var assistant =
        AiServices.builder(StreamingAssistant.class)
            .streamingChatModel(model)
            .chatMemoryProvider(id -> MessageWindowChatMemory.withMaxMessages(40))
            .registerListeners(capture.listeners())
            .build();

    for (var i = 0; i < 20; i++) {
      started(assistant.chat(ID, "question " + i));
    }
    model.awaitAll();

    assertThat(capture.outstanding()).isEqualTo(8);
    assertThat(capture.forgottenInvocations()).isEqualTo(12);
  }

  /** Answers held for invocations that never complete are bounded too. */
  @Test
  void theListenersAnswersAreBounded() throws Exception {
    var capture =
        ConversationCaptureListener.builder()
            .sessions(sessions)
            .conversationScoped("acme", "jordan")
            .clock(clock)
            .executor(Runnable::run)
            .mode(Mode.PER_EVENT)
            .stateLimit(8)
            .build();
    var onResponse =
        capture.listeners().stream()
            .filter(AiServiceResponseReceivedListener.class::isInstance)
            .map(AiServiceResponseReceivedListener.class::cast)
            .findFirst()
            .orElseThrow();

    for (var i = 0; i < 20; i++) {
      onResponse.onEvent(response(UUID.randomUUID(), "answer " + i));
    }

    assertThat(capture.outstanding()).isEqualTo(8);
    assertThat(capture.forgottenInvocations()).isEqualTo(12);
  }

  /** A final response event for one invocation; {@code request} is required from 1.17.0 on. */
  private static AiServiceResponseReceivedEvent response(UUID invocation, String text)
      throws ReflectiveOperationException {
    var context = InvocationContext.builder().invocationId(invocation).chatMemoryId(ID).build();
    var builder =
        AiServiceResponseReceivedEvent.builder()
            .invocationContext(context)
            .response(ChatResponse.builder().aiMessage(AiMessage.from(text)).build());
    try {
      builder
          .getClass()
          .getMethod("request", ChatRequest.class)
          .invoke(builder, ChatRequest.builder().messages(List.of(UserMessage.from("q"))).build());
    } catch (NoSuchMethodException absent) {
      // 1.6.0: the event carries no request.
    }
    return builder.build();
  }
}
