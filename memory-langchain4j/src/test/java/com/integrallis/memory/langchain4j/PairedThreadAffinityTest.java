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

import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.core.WorkingMemorySessions;
import com.integrallis.memory.langchain4j.ConversationCaptureListener.Mode;
import com.integrallis.memory.langchain4j.FailedModelCallTest.Answer;
import com.integrallis.memory.langchain4j.FailedModelCallTest.Failure;
import com.integrallis.memory.langchain4j.FailedModelCallTest.ScriptedModel;
import com.integrallis.memory.langchain4j.PairedStoreWindowTest.ParkedModel;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.guardrail.InputGuardrail;
import dev.langchain4j.guardrail.InputGuardrailResult;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.model.input.PromptTemplate;
import dev.langchain4j.rag.DefaultRetrievalAugmentor;
import dev.langchain4j.rag.content.Content;
import dev.langchain4j.rag.content.injector.DefaultContentInjector;
import dev.langchain4j.rag.content.retriever.ContentRetriever;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.TokenStream;
import dev.langchain4j.service.V;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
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
 * #349, third review of #357: the store gives a saved question to the invocation running on the
 * thread that saves it, whatever its words, so a rewritten, augmented or repeated question, or a
 * system message saved on another invocation's behalf, is never attributed by text. Each case is
 * one of the review's probes.
 */
class PairedThreadAffinityTest {

  private static final MemoryScope SESSION = MemoryScope.of("acme", "jordan").withSession("s1");
  private static final String ID = "acme/jordan/s1";
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");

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

  interface Assistant {
    String chat(@MemoryId String conversation, @dev.langchain4j.service.UserMessage String text);
  }

  private ConversationCaptureListener paired(Mode mode) {
    return ConversationCaptureListener.builder()
        .pairedWith(store)
        .clock(clock)
        .executor(Runnable::run)
        .mode(mode)
        .build();
  }

  /** A window of {@code max} that keeps a system message first where the line offers it. */
  private MessageWindowChatMemory keptFirst(Object id, int max) {
    var builder = MessageWindowChatMemory.builder().id(id).maxMessages(max).chatMemoryStore(store);
    try {
      builder
          .getClass()
          .getMethod("alwaysKeepSystemMessageFirst", Boolean.class)
          .invoke(builder, Boolean.TRUE);
    } catch (NoSuchMethodException absent) {
      // 1.6.0: no such option; a changed system message is appended.
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(e);
    }
    return builder.build();
  }

  private MessageWindowChatMemory window(Object id) {
    return MessageWindowChatMemory.builder().id(id).maxMessages(10).chatMemoryStore(store).build();
  }

  /** Holds every call open, in arrival order. */
  static final class Ordered implements StreamingChatModel {
    final List<StreamingChatResponseHandler> handlers = new CopyOnWriteArrayList<>();

    @Override
    public void doChat(ChatRequest request, StreamingChatResponseHandler handler) {
      handlers.add(handler);
    }
  }

  private static void started(TokenStream stream) {
    stream.onPartialResponse(token -> {}).onError(error -> {}).start();
  }

  private static ChatResponse answer(String text) {
    return ChatResponse.builder().aiMessage(AiMessage.from(text)).build();
  }

  private static void storingAugmented(Object builder) {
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
  }

  private List<MemoryMessage> transcript() {
    return sessions.get(SESSION, clock.instant()).map(s -> s.messages()).orElse(List.of());
  }

  private List<String> userLines() {
    return transcript().stream()
        .filter(m -> m.role() == MemoryMessage.Role.USER)
        .map(m -> (m.isFailed() ? "[failed] " : "") + m.content())
        .toList();
  }

  private List<String> context() {
    return sessions.get(SESSION, clock.instant()).orElseThrow().contextMessages().stream()
        .map(m -> m.role() + " " + m.content())
        .toList();
  }

  // --- P1b, P1c: a changed system message, kept first -----------------------

  /**
   * P1b: A asks a question, B (a changed system message) asks one A's contains. A is answered, B
   * fails: B's turn is the one marked.
   */
  @ParameterizedTest
  @MethodSource("com.integrallis.memory.langchain4j.FailedModelCallTest#modes")
  void aChangedSystemMessageAndAContainedQuestionMarkTheFailingInvocationsTurn(Mode mode) {
    var model = new Ordered();
    var assistant =
        AiServices.builder(Scheduled.class)
            .streamingChatModel(model)
            .chatMemoryProvider(id -> keptFirst(id, 10))
            .registerListeners(paired(mode).listeners())
            .build();

    started(assistant.chat(ID, "Monday", "Shall we book it for Friday?"));
    started(assistant.chat(ID, "Tuesday", "book"));
    model.handlers.get(0).onCompleteResponse(answer("Booked."));
    model.handlers.get(1).onError(new IllegalStateException("B down"));

    assertThat(userLines()).containsExactly("Shall we book it for Friday?", "[failed] book");
    assertThat(warnings).isEmpty();
  }

  /**
   * P1c: two invocations asking the identical question, each with its own system message; the first
   * fails. Its own turn, the earlier one, is marked, and the later stays.
   */
  @ParameterizedTest
  @MethodSource("com.integrallis.memory.langchain4j.FailedModelCallTest#modes")
  void aChangedSystemMessageAndAnIdenticalQuestionMarkTheFirstInvocationsOwnTurn(Mode mode) {
    var model = new Ordered();
    var assistant =
        AiServices.builder(Scheduled.class)
            .streamingChatModel(model)
            .chatMemoryProvider(id -> keptFirst(id, 10))
            .registerListeners(paired(mode).listeners())
            .build();

    started(assistant.chat(ID, "Monday", "continue"));
    started(assistant.chat(ID, "Tuesday", "continue"));
    model.handlers.get(0).onError(new IllegalStateException("A down"));

    assertThat(userLines()).containsExactly("[failed] continue", "continue");
    var users = transcript().stream().filter(m -> m.role() == MemoryMessage.Role.USER).toList();
    assertThat(users.get(0).createdAt()).isBefore(users.get(1).createdAt());
    assertThat(warnings).isEmpty();
  }

  // --- P2: identical questions, different stored augmentation ----------------

  /**
   * P2: two invocations ask "continue"; retrieval gives each different facts and the augmented
   * message is stored. The first is held in retrieval so the second is saved first. The first
   * fails: the turn carrying its facts is marked, and the context keeps the second's.
   */
  @ParameterizedTest
  @MethodSource("com.integrallis.memory.langchain4j.FailedModelCallTest#modes")
  void identicalQuestionsWithDifferentAugmentationEachMarkTheirOwnTurn(Mode mode) throws Exception {
    var model = new ParkedModel(2);
    var arrived = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var holding = new AtomicBoolean(true);
    var calls = new AtomicInteger();
    ContentRetriever retriever =
        query -> {
          var call = calls.incrementAndGet();
          if (holding.compareAndSet(true, false)) {
            arrived.countDown();
            try {
              assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            }
          }
          return List.of(Content.from(call == 1 ? "FACT-FOR-A" : "FACT-FOR-B"));
        };
    var builder =
        AiServices.builder(StreamingAssistant.class)
            .streamingChatModel(model)
            .chatMemoryProvider(this::window)
            .contentRetriever(retriever)
            .registerListeners(paired(mode).listeners());
    storingAugmented(builder);
    var assistant = builder.build();

    var first = Thread.ofVirtual().start(() -> started(assistant.chat(ID, "continue")));
    assertThat(arrived.await(10, TimeUnit.SECONDS)).isTrue();
    started(assistant.chat(ID, "continue"));
    release.countDown();
    first.join(10_000);
    model.awaitAll();

    model.containing("FACT-FOR-A").onError(new IllegalStateException("A down"));
    model.containing("FACT-FOR-B").onCompleteResponse(answer("answer from B"));

    assertThat(userLines())
        .filteredOn(line -> line.startsWith("[failed] "))
        .singleElement()
        .asString()
        .contains("FACT-FOR-A");
    assertThat(context()).hasSize(2).first().asString().contains("FACT-FOR-B");
  }

  // --- P3: retrieved content quoting another invocation's question ----------

  /**
   * P3: a content-first injector template, and retrieved content that quotes the other running
   * invocation's question. Each invocation keeps its own turn: "hi" answered, the flight question
   * failed, and no copy of either written beside them.
   */
  @ParameterizedTest
  @MethodSource("com.integrallis.memory.langchain4j.FailedModelCallTest#modes")
  void retrievedContentQuotingAnotherQuestionDoesNotTakeItsTurn(Mode mode) throws Exception {
    var model = new ParkedModel(2);
    var arrived = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    ContentRetriever retriever =
        query -> {
          if (query.text().startsWith("What is my flight")) {
            arrived.countDown();
            try {
              assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            }
            return List.of(Content.from("Flight LX123."));
          }
          return List.of(Content.from("Earlier the user asked: What is my flight number?"));
        };
    var augmentor =
        DefaultRetrievalAugmentor.builder()
            .contentRetriever(retriever)
            .contentInjector(
                DefaultContentInjector.builder()
                    .promptTemplate(
                        PromptTemplate.from(
                            "Information:\n{{contents}}\n\nQuestion: {{userMessage}}"))
                    .build())
            .build();
    var builder =
        AiServices.builder(StreamingAssistant.class)
            .streamingChatModel(model)
            .chatMemoryProvider(this::window)
            .retrievalAugmentor(augmentor)
            .registerListeners(paired(mode).listeners());
    storingAugmented(builder);
    var assistant = builder.build();

    var first =
        Thread.ofVirtual().start(() -> started(assistant.chat(ID, "What is my flight number?")));
    assertThat(arrived.await(10, TimeUnit.SECONDS)).isTrue();
    started(assistant.chat(ID, "hi"));
    release.countDown();
    first.join(10_000);
    model.awaitAll();

    model.containing("Question: hi").onCompleteResponse(answer("hello!"));
    model.containing("LX123").onError(new IllegalStateException("flight question down"));

    assertThat(userLines()).hasSize(2);
    assertThat(userLines())
        .filteredOn(line -> line.startsWith("[failed] "))
        .singleElement()
        .asString()
        .contains("LX123");
  }

  // --- P4: a summarised window ending with a question like the stored tail --

  /**
   * P4: the stored conversation ends with an unanswered "c"; a summarising memory saves a summary
   * and a new "c" asked by the invocation running on this thread. The new "c" is a new turn, given
   * to that invocation.
   */
  @Test
  void aSummarisedWindowEndingWithANewQuestionLikeTheStoredTailIsANewTurn() {
    store.updateMessages(
        ID, List.of(UserMessage.from("a"), AiMessage.from("x"), UserMessage.from("c")));
    var before = transcript().getLast().createdAt();
    var invocation = UUID.randomUUID();
    store.pairing().expect(SESSION, invocation, "c");

    store.updateMessages(ID, List.of(AiMessage.from("Summary: talked."), UserMessage.from("c")));

    assertThat(store.pairing().settle(invocation).claimed()).isTrue();
    assertThat(transcript().getLast().createdAt()).isAfter(before);
  }

  // --- P6: an input guardrail that rewrites the question ---------------------

  /** Redacts a card number, as an input guardrail may, before the question reaches memory. */
  public static final class Redact implements InputGuardrail {
    @Override
    public InputGuardrailResult validate(UserMessage message) {
      return successWith(message.singleText().replace("4111-1111", "[card]"));
    }
  }

  /** Refuses every question before it reaches memory. */
  public static final class Refuse implements InputGuardrail {
    @Override
    public InputGuardrailResult validate(UserMessage message) {
      return failure("refused");
    }
  }

  /**
   * P6: the stored turn is the redacted one; its failure marks it, and the unredacted original is
   * never written anywhere.
   */
  @ParameterizedTest
  @MethodSource("com.integrallis.memory.langchain4j.FailedModelCallTest#modes")
  void aRewrittenQuestionThatFailsIsMarkedAndTheOriginalIsNeverWritten(Mode mode) {
    var model = new Ordered();
    var assistant =
        AiServices.builder(StreamingAssistant.class)
            .streamingChatModel(model)
            .chatMemoryProvider(this::window)
            .inputGuardrails(new Redact())
            .registerListeners(paired(mode).listeners())
            .build();

    started(assistant.chat(ID, "pay with 4111-1111 please"));
    model.handlers.getFirst().onError(new IllegalStateException("down"));

    assertThat(userLines()).containsExactly("[failed] pay with [card] please");
    assertThat(transcript()).noneMatch(m -> m.content().contains("4111"));
  }

  /** P6b: completed, the redacted exchange is stored once, and the original never. */
  @ParameterizedTest
  @MethodSource("com.integrallis.memory.langchain4j.FailedModelCallTest#modes")
  void aRewrittenQuestionThatCompletesIsStoredOnceAndTheOriginalNever(Mode mode) {
    var model = new Ordered();
    var assistant =
        AiServices.builder(StreamingAssistant.class)
            .streamingChatModel(model)
            .chatMemoryProvider(this::window)
            .inputGuardrails(new Redact())
            .registerListeners(paired(mode).listeners())
            .build();

    started(assistant.chat(ID, "pay with 4111-1111 please"));
    model.handlers.getFirst().onCompleteResponse(answer("paid"));

    assertThat(context()).containsExactly("USER pay with [card] please", "ASSISTANT paid");
    assertThat(transcript()).noneMatch(m -> m.content().contains("4111"));
  }

  /**
   * A guardrail that refuses the question fails the invocation before memory: paired, the listener
   * writes nothing of its own, so the refused words are not stored.
   */
  @ParameterizedTest
  @MethodSource("com.integrallis.memory.langchain4j.FailedModelCallTest#modes")
  void aRefusedQuestionIsNotWrittenByThePairedListener(Mode mode) {
    var assistant =
        AiServices.builder(Assistant.class)
            .chatModel(new ScriptedModel().then(new Answer("unused")).blocking())
            .chatMemoryProvider(this::window)
            .inputGuardrails(new Refuse())
            .registerListeners(paired(mode).listeners())
            .build();

    assertThatThrownBy(() -> assistant.chat(ID, "pay with 4111-1111 please"));

    assertThat(transcript()).isEmpty();
  }

  // --- The thread's invocation is cleared -------------------------------------

  /**
   * After every outcome, on a pooled thread reused for the next call, nothing of the last
   * invocation is left on the thread: a completed stream, a failed blocking call, a call refused by
   * a guardrail, and a call the model fails by throwing.
   */
  @ParameterizedTest
  @MethodSource("com.integrallis.memory.langchain4j.FailedModelCallTest#modes")
  void nothingIsLeftOnAPooledThreadAfterAnyOutcome(Mode mode) throws Exception {
    var capture = paired(mode);
    var streamingModel = new Ordered();
    var duringTheCall = new CopyOnWriteArrayList<Boolean>();
    ContentRetriever observing =
        query -> {
          duringTheCall.add(store.pairing().current().isPresent());
          return List.of();
        };
    var streaming =
        AiServices.builder(StreamingAssistant.class)
            .streamingChatModel(streamingModel)
            .chatMemoryProvider(this::window)
            .contentRetriever(observing)
            .registerListeners(capture.listeners())
            .build();
    var failing =
        AiServices.builder(Assistant.class)
            .chatModel(
                new ScriptedModel()
                    .then(new Failure(new IllegalStateException("model down")))
                    .blocking())
            .chatMemoryProvider(this::window)
            .registerListeners(capture.listeners())
            .build();
    var refused =
        AiServices.builder(Assistant.class)
            .chatModel(new ScriptedModel().then(new Answer("unused")).blocking())
            .chatMemoryProvider(this::window)
            .inputGuardrails(new Refuse())
            .registerListeners(capture.listeners())
            .build();
    var pool = Executors.newSingleThreadExecutor();
    try {
      var left = new ArrayList<Boolean>();
      pool.submit(() -> started(streaming.chat(ID, "one"))).get(10, TimeUnit.SECONDS);
      streamingModel.handlers.getFirst().onCompleteResponse(answer("done"));
      left.add(pool.submit(() -> store.pairing().current().isPresent()).get());
      pool.submit(() -> swallow(() -> failing.chat(ID, "two"))).get(10, TimeUnit.SECONDS);
      left.add(pool.submit(() -> store.pairing().current().isPresent()).get());
      pool.submit(() -> swallow(() -> refused.chat(ID, "three"))).get(10, TimeUnit.SECONDS);
      left.add(pool.submit(() -> store.pairing().current().isPresent()).get());

      // The invocation was on the thread while it ran (retrieval runs between the started event
      // and the save), and was gone after each outcome.
      assertThat(duringTheCall).containsExactly(true);
      assertThat(left).containsExactly(false, false, false);

      // A later save on the same thread, outside any invocation, is attributed to none.
      pool.submit(
              () ->
                  store.updateMessages(
                      ID,
                      List.of(
                          UserMessage.from("one"),
                          AiMessage.from("done"),
                          UserMessage.from("four"))))
          .get(10, TimeUnit.SECONDS);
      assertThat(store.pairing().outstanding()).isZero();
    } finally {
      pool.shutdownNow();
    }
  }

  private static void swallow(Runnable call) {
    try {
      call.run();
    } catch (RuntimeException expected) {
      // The outcome under test is what is left on the thread, not the exception.
    }
  }

  // --- Where thread affinity does not hold -----------------------------------

  /**
   * A save on another thread than the invocation started on (LangChain4j 1.23.0's asynchronous AI
   * services save through {@code updateMessagesAsync}): the text rules decide, and each such claim
   * is counted.
   */
  @Test
  void aSaveOnAnotherThreadFallsBackToTheTextRulesAndIsCounted() throws Exception {
    var invocation = UUID.randomUUID();
    var announcer =
        Thread.ofVirtual().start(() -> store.pairing().expect(SESSION, invocation, "elsewhere"));
    announcer.join(10_000);

    store.updateMessagesAsync(ID, List.of(UserMessage.from("elsewhere"))).get(10, TimeUnit.SECONDS);

    assertThat(store.pairing().settle(invocation).claimed()).isTrue();
    assertThat(store.textMatchedClaims()).isEqualTo(1);
  }
}
