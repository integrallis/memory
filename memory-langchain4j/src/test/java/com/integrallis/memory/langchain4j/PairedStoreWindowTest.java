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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.extraction.ExtractedMemory;
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.core.WorkingMemorySessions;
import com.integrallis.memory.langchain4j.ConversationCaptureListener.Mode;
import com.integrallis.memory.langchain4j.FailedModelCallTest.Answer;
import com.integrallis.memory.langchain4j.FailedModelCallTest.Failure;
import com.integrallis.memory.langchain4j.FailedModelCallTest.ScriptedModel;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.rag.content.retriever.ContentRetriever;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.TokenStream;
import dev.langchain4j.service.V;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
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
 * #349, review of #351: the store paired with the capture listener under a small window, a system
 * message, repeated questions and invocations that overlap. Each case marks the turn of the
 * invocation that failed, and only that one.
 */
class PairedStoreWindowTest {

  private static final MemoryScope SESSION = MemoryScope.of("acme", "jordan").withSession("s1");
  private static final String ID = "acme/jordan/s1";
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");

  /**
   * A clock that moves a second on every reading, as a real one moves between turns: a fixed clock
   * gives every turn one timestamp and hides which of two equal turns was marked.
   */
  private static final class Ticking extends Clock {
    private final AtomicLong seconds = new AtomicLong();

    @Override
    public ZoneOffset getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(java.time.ZoneId zone) {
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
  private final List<LogRecord> warnings = new ArrayList<>();
  private final Handler recorder =
      new Handler() {
        @Override
        public void publish(LogRecord record) {
          if (record.getLevel().intValue() >= Level.WARNING.intValue()) {
            warnings.add(record);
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

  // --- Fixtures -------------------------------------------------------------

  interface Assistant {
    String chat(@MemoryId String conversation, @dev.langchain4j.service.UserMessage String text);
  }

  /** A system message that changes with every call. */
  interface Scheduled {
    @dev.langchain4j.service.SystemMessage("Today is {{day}}.")
    TokenStream chat(
        @MemoryId String conversation,
        @V("day") String day,
        @dev.langchain4j.service.UserMessage String text);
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

  /**
   * A window of {@code max} messages over the store that keeps the system message first where the
   * line offers that (1.17.0+); 1.6.0 has no such option and appends a changed system message.
   */
  private MessageWindowChatMemory window(Object id, int max) {
    var builder = MessageWindowChatMemory.builder().id(id).maxMessages(max).chatMemoryStore(store);
    try {
      builder
          .getClass()
          .getMethod("alwaysKeepSystemMessageFirst", Boolean.class)
          .invoke(builder, Boolean.TRUE);
    } catch (NoSuchMethodException absent) {
      // 1.6.0: the option does not exist.
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(e);
    }
    return builder.build();
  }

  /** A streaming model that holds every call open, keyed by the last user text it was sent. */
  static final class ParkedModel implements StreamingChatModel {
    final Map<String, StreamingChatResponseHandler> held = new ConcurrentHashMap<>();
    final CountDownLatch[] arrivals;

    ParkedModel(int expected) {
      arrivals = new CountDownLatch[] {new CountDownLatch(expected)};
    }

    @Override
    public void doChat(ChatRequest request, StreamingChatResponseHandler handler) {
      held.put(lastUserText(request), handler);
      arrivals[0].countDown();
    }

    void awaitAll() throws InterruptedException {
      assertThat(arrivals[0].await(10, TimeUnit.SECONDS)).isTrue();
    }

    StreamingChatResponseHandler containing(String text) {
      return held.entrySet().stream()
          .filter(e -> e.getKey().contains(text))
          .map(Map.Entry::getValue)
          .findFirst()
          .orElseThrow();
    }
  }

  private static String lastUserText(ChatRequest request) {
    String text = null;
    for (ChatMessage message : request.messages()) {
      if (message instanceof UserMessage user) {
        text = user.singleText();
      }
    }
    return text;
  }

  private static ChatResponse answer(String text) {
    return ChatResponse.builder().aiMessage(AiMessage.from(text)).build();
  }

  private static TokenStream started(TokenStream stream) {
    stream.onPartialResponse(token -> {}).onError(error -> {}).start();
    return stream;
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

  // --- 1. Repeated questions in a small window -------------------------------

  /**
   * The third "continue" is a new turn, not the second one found again by its words; it is the one
   * marked failed, and the answered "continue" before it stays as it was.
   */
  @ParameterizedTest
  @MethodSource("com.integrallis.memory.langchain4j.FailedModelCallTest#modes")
  void aRepeatedQuestionThatFailsMarksItsOwnTurnNotTheAnsweredOneBeforeIt(Mode mode) {
    var assistant = assistant(mode, 4);

    assistant.chat(ID, "continue");
    assistant.chat(ID, "continue");
    assertThatThrownBy(() -> assistant.chat(ID, "continue")).hasMessage("model down");

    assertThat(lines())
        .containsExactly(
            "ASSISTANT one", "USER continue", "ASSISTANT two", "USER [failed] continue");
    // Each turn is the one that was said there: the transcript stays in the order it was said.
    assertThat(createdAt()).isSorted();
    assertThat(warnings).isEmpty();
  }

  private List<Instant> createdAt() {
    return sessions.get(SESSION, clock.instant()).orElseThrow().messages().stream()
        .map(MemoryMessage::createdAt)
        .toList();
  }

  /**
   * As above, after extraction consumed the answered "continue": nothing staged from a successful
   * exchange may be discarded as extracted from a failed turn.
   */
  @ParameterizedTest
  @MethodSource("com.integrallis.memory.langchain4j.FailedModelCallTest#modes")
  void aRepeatedQuestionThatFailsDiscardsNothingExtractedFromTheAnsweredOne(Mode mode) {
    var assistant = assistant(mode, 4);

    assistant.chat(ID, "continue");
    assistant.chat(ID, "continue");
    var staged =
        sessions.extractAndStage(
            SESSION,
            (messages, now) ->
                messages.stream()
                    .filter(m -> m.role() == MemoryMessage.Role.ASSISTANT)
                    .map(m -> ExtractedMemory.semantic("said " + m.content()))
                    .toList(),
            clock.instant());
    assertThat(staged).isNotEmpty();
    assertThatThrownBy(() -> assistant.chat(ID, "continue")).hasMessage("model down");

    assertThat(sessions.get(SESSION, clock.instant()).orElseThrow().staged()).hasSameSizeAs(staged);
    assertThat(sessions.discards().stagedFailedTurn()).isZero();
    assertThat(lines()).last().isEqualTo("USER [failed] continue");
    assertThat(createdAt()).isSorted();
  }

  private Assistant assistant(Mode mode, int max) {
    return AiServices.builder(Assistant.class)
        .chatModel(
            new ScriptedModel()
                .then(new Answer("one"))
                .then(new Answer("two"))
                .then(new Failure(new IllegalStateException("model down")))
                .blocking())
        .chatMemoryProvider(id -> window(id, max))
        .registerListeners(paired(mode).listeners())
        .build();
  }

  interface Briefed {
    @dev.langchain4j.service.SystemMessage("Be brief.")
    String chat(@MemoryId String conversation, @dev.langchain4j.service.UserMessage String text);
  }

  /**
   * A system message and a window of three, so turns leave the window around the failed one: the
   * system message stays first, the failed question stays marked and in its place, nothing is
   * written twice, and the request after the failure does not carry the failed question.
   */
  @ParameterizedTest
  @MethodSource("com.integrallis.memory.langchain4j.FailedModelCallTest#modes")
  void aSystemMessageAndASmallWindowKeepTheFailedTurnMarkedAndInPlace(Mode mode) {
    var model =
        new ScriptedModel()
            .then(new Answer("one"))
            .then(new Failure(new IllegalStateException("model down")))
            .then(new Answer("three"));
    var assistant =
        AiServices.builder(Briefed.class)
            .chatModel(model.blocking())
            .chatMemoryProvider(id -> window(id, 3))
            .registerListeners(paired(mode).listeners())
            .build();

    assistant.chat(ID, "a");
    assertThatThrownBy(() -> assistant.chat(ID, "b")).hasMessage("model down");
    assistant.chat(ID, "c");

    assertThat(lines())
        .containsExactly("SYSTEM Be brief.", "USER [failed] b", "USER c", "ASSISTANT three");
    assertThat(createdAt()).isSorted();
    assertThat(model.requests.get(2).messages())
        .filteredOn(m -> m instanceof UserMessage)
        .extracting(m -> ((UserMessage) m).singleText())
        .containsExactly("c");
    assertThat(warnings).isEmpty();
  }

  // --- 2. Which save is a question, and whose ------------------------------

  /**
   * A system message that changes per call is saved first; with the system message kept first the
   * saved window then ends with the running invocation's question. That save is not a new question
   * and must not be handed to anyone: the failing invocation's own question is the one marked, and
   * the store, correctly paired, does not warn.
   */
  @ParameterizedTest
  @MethodSource("com.integrallis.memory.langchain4j.FailedModelCallTest#modes")
  void aChangedSystemMessageSavedBeforeTheQuestionIsNotTakenForIt(Mode mode) throws Exception {
    var model = new ParkedModel(2);
    var assistant =
        AiServices.builder(Scheduled.class)
            .streamingChatModel(model)
            .chatMemoryProvider(id -> window(id, 6))
            .registerListeners(paired(mode).listeners())
            .build();

    started(assistant.chat(ID, "Monday", "first"));
    started(assistant.chat(ID, "Tuesday", "second"));
    model.awaitAll();
    model.containing("second").onError(new IllegalStateException("model down"));

    assertThat(userLines()).containsExactly("USER first", "USER [failed] second");
    assertThat(warnings).isEmpty();

    model.containing("first").onCompleteResponse(answer("Noted."));

    assertThat(userLines()).containsExactly("USER first", "USER [failed] second");
    assertThat(lines()).contains("ASSISTANT Noted.");
  }

  /**
   * Two invocations on one conversation whose questions reach the store in the opposite order to
   * the one they started in: the first is held in retrieval until the second has been saved. Each
   * invocation's failure marks its own question.
   */
  @ParameterizedTest
  @MethodSource("com.integrallis.memory.langchain4j.FailedModelCallTest#modes")
  void overlappingInvocationsSavedOutOfOrderEachMarkTheirOwnTurn(Mode mode) throws Exception {
    var model = new ParkedModel(2);
    var firstInRetrieval = new CountDownLatch(1);
    var releaseFirst = new CountDownLatch(1);
    ContentRetriever retriever =
        query -> {
          if (query.text().contains("first")) {
            firstInRetrieval.countDown();
            try {
              assertThat(releaseFirst.await(10, TimeUnit.SECONDS)).isTrue();
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            }
          }
          return List.of();
        };
    var assistant =
        AiServices.builder(StreamingAssistant.class)
            .streamingChatModel(model)
            .chatMemoryProvider(id -> window(id, 6))
            .contentRetriever(retriever)
            .registerListeners(paired(mode).listeners())
            .build();

    var first = Thread.ofVirtual().start(() -> started(assistant.chat(ID, "first")));
    assertThat(firstInRetrieval.await(10, TimeUnit.SECONDS)).isTrue();
    started(assistant.chat(ID, "second"));
    releaseFirst.countDown();
    first.join(10_000);
    model.awaitAll();

    model.containing("first").onError(new IllegalStateException("model down"));

    assertThat(userLines()).containsExactly("USER second", "USER [failed] first");
    assertThat(warnings).isEmpty();
  }

  // --- 5. Bounded ------------------------------------------------------------

  /**
   * Invocations whose outcome is never reported (held open here for good) must not accumulate: what
   * the pairing and the listener keep per conversation is bounded.
   */
  @Test
  void invocationsThatNeverEndDoNotAccumulate() throws Exception {
    var model = new ParkedModel(200);
    var capture = paired(Mode.PER_EVENT);
    var assistant =
        AiServices.builder(StreamingAssistant.class)
            .streamingChatModel(model)
            .chatMemoryProvider(id -> window(id, 4))
            .registerListeners(capture.listeners())
            .build();

    for (var i = 0; i < 200; i++) {
      started(assistant.chat(ID, "question " + i));
    }
    model.awaitAll();

    assertThat(store.pairing().outstanding()).isEqualTo(StorePairing.PER_SESSION);
    assertThat(store.forgottenInvocations()).isEqualTo(200 - StorePairing.PER_SESSION);
    // Paired, the listener holds no per-invocation state of its own: the pairing holds the
    // question. Its own bounds are tested in PairedStoreReviewTest, in a mode that fills them.
    assertThat(capture.outstanding()).isZero();

    // The newest invocations are still paired: the last one's failure marks its own turn.
    model.containing("question 199").onError(new IllegalStateException("model down"));
    assertThat(userLines()).last().isEqualTo("USER [failed] question 199");
  }
}
