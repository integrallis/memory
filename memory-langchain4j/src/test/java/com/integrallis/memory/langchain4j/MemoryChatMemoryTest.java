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
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.guardrail.InputGuardrail;
import dev.langchain4j.guardrail.InputGuardrailResult;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.ChatModel;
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
import dev.langchain4j.store.memory.chat.InMemoryChatMemoryStore;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * #349: {@link MemoryChatMemory} keeps an AI Service's conversation in working memory, one turn per
 * add, and with {@link ConversationCaptureListener} built on its provider a failed question is
 * marked by identity. Every case the reviews of #351 to #358 found against the store pairing is
 * re-expressed here against the chat memory, plus nested services, guardrails, retrieval, tools,
 * streaming failures and concurrent invocations on one conversation.
 */
class MemoryChatMemoryTest {

  private static final MemoryScope SESSION = MemoryScope.of("acme", "jordan").withSession("s1");
  private static final MemoryScope DEFAULT =
      MemoryScope.of("acme", "jordan")
          .withSession(ConversationCaptureListener.DEFAULT_CONVERSATION_ID);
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
  private final MemoryChatMemoryProvider memory = provider(0);

  private final List<String> warnings = new CopyOnWriteArrayList<>();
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
  private final Logger listenerLog = Logger.getLogger(ConversationCaptureListener.class.getName());

  @BeforeEach
  void recordWarnings() {
    listenerLog.addHandler(recorder);
  }

  @AfterEach
  void tearDown() {
    listenerLog.removeHandler(recorder);
    engine.close();
  }

  private MemoryChatMemoryProvider provider(int maxMessages) {
    var builder =
        MemoryChatMemoryProvider.builder()
            .sessions(sessions)
            .conversationScoped("acme", "jordan")
            .clock(clock)
            .executor(Runnable::run);
    if (maxMessages > 0) {
      builder.maxMessages(maxMessages);
    }
    return builder.build();
  }

  private ConversationCaptureListener capture(Mode mode) {
    return capture(mode, memory);
  }

  private ConversationCaptureListener capture(Mode mode, MemoryChatMemoryProvider on) {
    return ConversationCaptureListener.builder()
        .chatMemory(on)
        .clock(clock)
        .executor(Runnable::run)
        .mode(mode)
        .build();
  }

  // --- Fixtures -------------------------------------------------------------

  interface Assistant {
    String chat(@MemoryId String conversation, @dev.langchain4j.service.UserMessage String text);
  }

  interface Stateless {
    String chat(@dev.langchain4j.service.UserMessage String text);
  }

  interface StreamingAssistant {
    TokenStream chat(
        @MemoryId String conversation, @dev.langchain4j.service.UserMessage String text);
  }

  interface Scheduled {
    @dev.langchain4j.service.SystemMessage("Today is {{day}}.")
    TokenStream chat(
        @MemoryId String conversation,
        @V("day") String day,
        @dev.langchain4j.service.UserMessage String text);
  }

  interface Judge {
    String judge(@dev.langchain4j.service.UserMessage String text);
  }

  interface JudgeWithMemory {
    String judge(@MemoryId String conversation, @dev.langchain4j.service.UserMessage String text);
  }

  /** A blocking model that answers each request with the next scripted step. */
  private static final class Scripted implements ChatModel {
    final Deque<Function<ChatRequest, ChatResponse>> steps = new ArrayDeque<>();
    final List<ChatRequest> requests = new CopyOnWriteArrayList<>();

    Scripted answer(String text) {
      steps.add(request -> ChatResponse.builder().aiMessage(AiMessage.from(text)).build());
      return this;
    }

    Scripted fail() {
      steps.add(
          request -> {
            throw new IllegalStateException("model down");
          });
      return this;
    }

    Scripted callTool(String id, String name) {
      steps.add(
          request ->
              ChatResponse.builder()
                  .aiMessage(
                      AiMessage.from(
                          ToolExecutionRequest.builder().id(id).name(name).arguments("{}").build()))
                  .build());
      return this;
    }

    @Override
    public ChatResponse doChat(ChatRequest request) {
      requests.add(request);
      return steps.remove().apply(request);
    }
  }

  /** A streaming model that holds every call open, in arrival order. */
  private static final class Held implements StreamingChatModel {
    final List<StreamingChatResponseHandler> handlers = new CopyOnWriteArrayList<>();
    final Map<String, StreamingChatResponseHandler> byQuestion = new ConcurrentHashMap<>();

    /**
     * The question the calling thread is asking, when a test runs several at once: the request's
     * last user message is another invocation's question when they interleave on one conversation.
     */
    static final ThreadLocal<String> ASKING = new ThreadLocal<>();

    @Override
    public void doChat(ChatRequest request, StreamingChatResponseHandler handler) {
      handlers.add(handler);
      var asking = ASKING.get();
      byQuestion.put(asking != null ? asking : lastUserText(request), handler);
    }

    StreamingChatResponseHandler containing(String part) {
      return byQuestion.entrySet().stream()
          .filter(e -> e.getKey().contains(part))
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

  private static List<String> userTexts(ChatRequest request) {
    return request.messages().stream()
        .filter(UserMessage.class::isInstance)
        .map(m -> ((UserMessage) m).singleText())
        .toList();
  }

  private static ChatResponse answer(String text) {
    return ChatResponse.builder().aiMessage(AiMessage.from(text)).build();
  }

  private static void started(TokenStream stream) {
    stream.onPartialResponse(token -> {}).onError(error -> {}).start();
  }

  private static void swallow(Runnable call) {
    try {
      call.run();
    } catch (RuntimeException expected) {
      // The outcome under test is what working memory holds.
    }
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

  private List<MemoryMessage> transcript(MemoryScope session) {
    return sessions.get(session, clock.instant()).map(s -> s.messages()).orElse(List.of());
  }

  private List<String> lines(MemoryScope session) {
    return transcript(session).stream()
        .map(m -> m.role() + (m.isFailed() ? " [failed] " : " ") + m.content())
        .toList();
  }

  private List<String> lines() {
    return lines(SESSION);
  }

  private List<String> userLines() {
    return lines().stream().filter(line -> line.startsWith("USER")).toList();
  }

  private List<String> failedLines() {
    return lines().stream().filter(line -> line.contains(" [failed] ")).toList();
  }

  // --- The memory itself --------------------------------------------------------

  @Test
  void eachAddIsOneTurnAndMessagesAreTheConversation() {
    var chat = memory.get(ID);
    chat.add(UserMessage.from("hi"));
    chat.add(AiMessage.from("hello"));
    chat.add(UserMessage.from("hi"));

    assertThat(lines()).containsExactly("USER hi", "ASSISTANT hello", "USER hi");
    assertThat(chat.messages())
        .containsExactly(UserMessage.from("hi"), AiMessage.from("hello"), UserMessage.from("hi"));
  }

  @Test
  void aSystemMessageIsKeptOnceAndFirstAndReplacedWhenItChanges() {
    var chat = memory.get(ID);
    chat.add(SystemMessage.from("Be brief."));
    chat.add(UserMessage.from("hi"));
    chat.add(SystemMessage.from("Be brief."));
    chat.add(SystemMessage.from("Be kind."));

    assertThat(lines()).containsExactly("SYSTEM Be kind.", "USER hi");
  }

  @Test
  void theWindowKeepsTheSystemMessageAndTheNewestTurnsAndLeavesFailedTurnsOut() {
    var small = provider(3);
    var chat = small.get(ID);
    chat.add(SystemMessage.from("S"));
    for (var i = 1; i <= 4; i++) {
      chat.add(UserMessage.from("q" + i));
    }
    var last = transcript(SESSION).getLast();
    sessions.markTurnFailed(SESSION, last, clock.instant());

    assertThat(chat.messages())
        .containsExactly(SystemMessage.from("S"), UserMessage.from("q2"), UserMessage.from("q3"));
    assertThat(lines()).hasSize(5);
  }

  /**
   * Erasing a conversation is {@code forget()}, through the discard path; {@code clear()} is not.
   */
  @Test
  void forgettingDiscardsWhatWasStagedAsCleared() {
    var chat = (MemoryChatMemory) memory.get(ID);
    chat.add(UserMessage.from("I moved to Lisbon."));
    stageEverything();

    chat.forget();

    assertThat(chat.messages()).isEmpty();
    assertThat(sessions.discards().stagedCleared()).isEqualTo(1);
  }

  private List<String> stageEverything() {
    var offered = new ArrayList<String>();
    sessions.extractAndStage(
        SESSION,
        (messages, now) -> {
          messages.forEach(m -> offered.add(m.role() + ":" + m.content()));
          return messages.stream()
              .map(m -> ExtractedMemory.semantic("fact about " + m.content()))
              .toList();
        },
        clock.instant());
    return offered;
  }

  // --- A failed call, by identity ------------------------------------------

  @ParameterizedTest
  @MethodSource("com.integrallis.memory.langchain4j.FailedModelCallTest#modes")
  void aFailedBlockingCallMarksItsQuestionAndTheNextRequestLeavesItOut(Mode mode) {
    var model = new Scripted().fail().answer("Noted.");
    var assistant = blocking(mode, model);

    swallow(() -> assistant.chat(ID, "I moved to Lisbon."));
    assistant.chat(ID, "I prefer window seats.");

    assertThat(lines())
        .containsExactly(
            "USER [failed] I moved to Lisbon.", "USER I prefer window seats.", "ASSISTANT Noted.");
    assertThat(userTexts(model.requests.get(1))).containsExactly("I prefer window seats.");
  }

  private Assistant blocking(Mode mode, ChatModel model) {
    return AiServices.builder(Assistant.class)
        .chatModel(model)
        .chatMemoryProvider(memory)
        .registerListeners(capture(mode).listeners())
        .build();
  }

  @ParameterizedTest
  @MethodSource("com.integrallis.memory.langchain4j.FailedModelCallTest#modes")
  void aStreamFailingBeforeAnyTokenOrMidAnswerMarksItsQuestionAndKeepsNoPartialAnswer(Mode mode) {
    var model = new Held();
    var assistant = streaming(mode, model);

    started(assistant.chat(ID, "first"));
    started(assistant.chat(ID, "second"));
    model.containing("first").onError(new IllegalStateException("down"));
    model.containing("second").onPartialResponse("You moved ");
    model.containing("second").onError(new IllegalStateException("cut"));

    assertThat(lines()).containsExactly("USER [failed] first", "USER [failed] second");
  }

  private StreamingAssistant streaming(Mode mode, StreamingChatModel model) {
    return AiServices.builder(StreamingAssistant.class)
        .streamingChatModel(model)
        .chatMemoryProvider(memory)
        .registerListeners(capture(mode).listeners())
        .build();
  }

  @ParameterizedTest
  @MethodSource("com.integrallis.memory.langchain4j.FailedModelCallTest#modes")
  void aCompletedCallIsInWorkingMemoryOnce(Mode mode) {
    var held = new Held();
    blocking(mode, new Scripted().answer("Noted.")).chat(ID, "I moved to Lisbon.");
    started(streaming(mode, held).chat(ID, "I prefer window seats."));
    held.handlers.getFirst().onCompleteResponse(answer("Ok."));

    assertThat(lines())
        .containsExactly(
            "USER I moved to Lisbon.",
            "ASSISTANT Noted.",
            "USER I prefer window seats.",
            "ASSISTANT Ok.");
    assertThat(warnings).isEmpty();
  }

  /**
   * The repeated "continue" (the reviews of #351 and #354, and their run of equal questions): the
   * third "continue" fails and is the turn marked, whatever the window; nothing extraction staged
   * from the answered ones is discarded.
   */
  @ParameterizedTest
  @MethodSource("com.integrallis.memory.langchain4j.FailedModelCallTest#modes")
  void aRepeatedQuestionThatFailsMarksItsOwnTurnAndDiscardsNothingAnswered(Mode mode) {
    var small = provider(4);
    var assistant =
        AiServices.builder(Assistant.class)
            .chatModel(new Scripted().answer("one").answer("two").fail())
            .chatMemoryProvider(small)
            .registerListeners(capture(mode, small).listeners())
            .build();

    assistant.chat(ID, "continue");
    assistant.chat(ID, "continue");
    stageEverything();
    swallow(() -> assistant.chat(ID, "continue"));

    assertThat(lines())
        .containsExactly(
            "USER continue",
            "ASSISTANT one",
            "USER continue",
            "ASSISTANT two",
            "USER [failed] continue");
    assertThat(sessions.discards().stagedFailedTurn()).isZero();
  }

  // --- System messages that change per call (P1b, P1c) -----------------------

  @ParameterizedTest
  @MethodSource("com.integrallis.memory.langchain4j.FailedModelCallTest#modes")
  void aChangedSystemMessageAndAContainedQuestionMarkTheFailingInvocationsTurn(Mode mode) {
    var model = new Held();
    var assistant =
        AiServices.builder(Scheduled.class)
            .streamingChatModel(model)
            .chatMemoryProvider(memory)
            .registerListeners(capture(mode).listeners())
            .build();

    started(assistant.chat(ID, "Monday", "Shall we book it for Friday?"));
    started(assistant.chat(ID, "Tuesday", "book"));
    model.handlers.get(0).onCompleteResponse(answer("Booked."));
    model.handlers.get(1).onError(new IllegalStateException("B down"));

    assertThat(userLines())
        .containsExactly("USER Shall we book it for Friday?", "USER [failed] book");
    assertThat(lines()).filteredOn(l -> l.startsWith("SYSTEM")).hasSize(1);
  }

  @ParameterizedTest
  @MethodSource("com.integrallis.memory.langchain4j.FailedModelCallTest#modes")
  void aChangedSystemMessageAndAnIdenticalQuestionMarkTheFirstInvocationsOwnTurn(Mode mode) {
    var model = new Held();
    var assistant =
        AiServices.builder(Scheduled.class)
            .streamingChatModel(model)
            .chatMemoryProvider(memory)
            .registerListeners(capture(mode).listeners())
            .build();

    started(assistant.chat(ID, "Monday", "continue"));
    started(assistant.chat(ID, "Tuesday", "continue"));
    model.handlers.get(0).onError(new IllegalStateException("A down"));

    assertThat(userLines()).containsExactly("USER [failed] continue", "USER continue");
  }

  // --- Retrieval augmentation (P2, P3, the "book" containment) ------------------

  /** Two invocations, the first held in retrieval so the second is saved first. */
  private static final class Overlap {
    final CountDownLatch arrived = new CountDownLatch(1);
    final CountDownLatch release = new CountDownLatch(1);
    final AtomicBoolean holding = new AtomicBoolean(true);

    void holdFirst() {
      if (holding.compareAndSet(true, false)) {
        arrived.countDown();
        try {
          assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      }
    }

    void run(Runnable first, Runnable second) throws Exception {
      var thread = Thread.ofVirtual().start(first);
      assertThat(arrived.await(10, TimeUnit.SECONDS)).isTrue();
      second.run();
      release.countDown();
      thread.join(10_000);
    }
  }

  @ParameterizedTest
  @MethodSource("com.integrallis.memory.langchain4j.FailedModelCallTest#modes")
  void identicalQuestionsWithDifferentAugmentationEachMarkTheirOwnTurn(Mode mode) throws Exception {
    var model = new Held();
    var overlap = new Overlap();
    var calls = new AtomicInteger();
    ContentRetriever retriever =
        query -> {
          var call = calls.incrementAndGet();
          overlap.holdFirst();
          return List.of(Content.from(call == 1 ? "FACT-FOR-A" : "FACT-FOR-B"));
        };
    var builder =
        AiServices.builder(StreamingAssistant.class)
            .streamingChatModel(model)
            .chatMemoryProvider(memory)
            .contentRetriever(retriever)
            .registerListeners(capture(mode).listeners());
    storingAugmented(builder);
    var assistant = builder.build();

    overlap.run(
        () -> started(assistant.chat(ID, "continue")),
        () -> started(assistant.chat(ID, "continue")));
    model.containing("FACT-FOR-A").onError(new IllegalStateException("A down"));
    model.containing("FACT-FOR-B").onCompleteResponse(answer("answer from B"));

    assertThat(failedLines()).singleElement().asString().contains("FACT-FOR-A");
  }

  @ParameterizedTest
  @MethodSource("com.integrallis.memory.langchain4j.FailedModelCallTest#modes")
  void retrievedContentQuotingAnotherQuestionDoesNotTakeItsTurn(Mode mode) throws Exception {
    var model = new Held();
    var overlap = new Overlap();
    ContentRetriever retriever =
        query -> {
          if (query.text().startsWith("What is my flight")) {
            overlap.holdFirst();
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
            .chatMemoryProvider(memory)
            .retrievalAugmentor(augmentor)
            .registerListeners(capture(mode).listeners());
    storingAugmented(builder);
    var assistant = builder.build();

    overlap.run(
        () -> started(assistant.chat(ID, "What is my flight number?")),
        () -> started(assistant.chat(ID, "hi")));
    model.containing("Question: hi").onCompleteResponse(answer("hello!"));
    model.containing("LX123").onError(new IllegalStateException("down"));

    assertThat(userLines()).hasSize(2);
    assertThat(failedLines()).singleElement().asString().contains("LX123");
  }

  @ParameterizedTest
  @MethodSource("com.integrallis.memory.langchain4j.FailedModelCallTest#modes")
  void aShortQuestionDoesNotTakeTheTurnOfALongerOneThatContainsIt(Mode mode) throws Exception {
    var model = new Held();
    var overlap = new Overlap();
    ContentRetriever retriever =
        query -> {
          if (query.text().equals("book")) {
            overlap.holdFirst();
          }
          return List.of(Content.from("Flights to Lisbon are available on Friday."));
        };
    var builder =
        AiServices.builder(StreamingAssistant.class)
            .streamingChatModel(model)
            .chatMemoryProvider(memory)
            .contentRetriever(retriever)
            .registerListeners(capture(mode).listeners());
    storingAugmented(builder);
    var assistant = builder.build();

    overlap.run(
        () -> started(assistant.chat(ID, "book")),
        () -> started(assistant.chat(ID, "Shall we book it for Friday?")));
    model.containing("Shall we book").onError(new IllegalStateException("down"));

    assertThat(userLines()).hasSize(2);
    assertThat(failedLines()).singleElement().asString().contains("Shall we book it for Friday?");
  }

  // --- Input guardrails (P6, P6b, refusal) ------------------------------------

  /** Redacts a card number before the question reaches memory. */
  public static final class Redact implements InputGuardrail {
    @Override
    public InputGuardrailResult validate(UserMessage message) {
      return successWith(message.singleText().replace("4111-1111", "[card]"));
    }
  }

  /** Refuses every question. */
  public static final class Refuse implements InputGuardrail {
    @Override
    public InputGuardrailResult validate(UserMessage message) {
      return failure("refused");
    }
  }

  @ParameterizedTest
  @MethodSource("com.integrallis.memory.langchain4j.FailedModelCallTest#modes")
  void aRedactedQuestionIsStoredRedactedMarkedOnFailureAndTheOriginalIsNeverWritten(Mode mode) {
    var assistant =
        AiServices.builder(Assistant.class)
            .chatModel(new Scripted().fail().answer("paid"))
            .chatMemoryProvider(memory)
            .inputGuardrails(new Redact())
            .registerListeners(capture(mode).listeners())
            .build();

    swallow(() -> assistant.chat(ID, "pay with 4111-1111 please"));
    assistant.chat(ID, "pay with 4111-1111 please");

    assertThat(lines())
        .containsExactly(
            "USER [failed] pay with [card] please",
            "USER pay with [card] please",
            "ASSISTANT paid");
    assertThat(transcript(SESSION)).noneMatch(m -> m.content().contains("4111"));
  }

  @ParameterizedTest
  @MethodSource("com.integrallis.memory.langchain4j.FailedModelCallTest#modes")
  void aRefusedQuestionIsNotWritten(Mode mode) {
    var capture = capture(mode);
    var assistant =
        AiServices.builder(Assistant.class)
            .chatModel(new Scripted().answer("unused"))
            .chatMemoryProvider(memory)
            .inputGuardrails(new Refuse())
            .registerListeners(capture.listeners())
            .build();

    swallow(() -> assistant.chat(ID, "pay with 4111-1111 please"));

    assertThat(transcript(SESSION)).isEmpty();
  }

  // --- Nested AI services (Q1a, Q1b, Q1c) -------------------------------------

  /** An LLM-as-judge input guardrail: it asks another AI service. */
  public static final class JudgeGuard implements InputGuardrail {
    private final Judge judge;

    JudgeGuard(Judge judge) {
      this.judge = judge;
    }

    @Override
    public InputGuardrailResult validate(UserMessage message) {
      judge.judge("Is this safe? " + message.singleText());
      return success();
    }
  }

  private Judge judge(ConversationCaptureListener capture) {
    return AiServices.builder(Judge.class)
        .chatModel(new Scripted().answer("safe").answer("safe").answer("safe"))
        .registerListeners(capture.listeners())
        .build();
  }

  @ParameterizedTest
  @MethodSource("com.integrallis.memory.langchain4j.FailedModelCallTest#modes")
  void aNestedJudgeThenARedactionStillMarksTheInvocationsOwnQuestion(Mode mode) {
    var capture = capture(mode);
    var assistant =
        AiServices.builder(Assistant.class)
            .chatModel(new Scripted().fail())
            .chatMemoryProvider(memory)
            .inputGuardrails(new JudgeGuard(judge(capture)), new Redact())
            .registerListeners(capture.listeners())
            .build();

    swallow(() -> assistant.chat(ID, "pay with 4111-1111 please"));

    assertThat(lines()).containsExactly("USER [failed] pay with [card] please");
    assertThat(memory.unattributedQuestions()).isZero();
  }

  @ParameterizedTest
  @MethodSource("com.integrallis.memory.langchain4j.FailedModelCallTest#modes")
  void identicalQuestionsThroughAJudgeEachMarkTheirOwnTurn(Mode mode) throws Exception {
    var capture = capture(mode);
    var model = new Held();
    var overlap = new Overlap();
    var calls = new AtomicInteger();
    ContentRetriever retriever =
        query -> {
          var call = calls.incrementAndGet();
          overlap.holdFirst();
          return List.of(Content.from(call == 1 ? "FACT-FOR-A" : "FACT-FOR-B"));
        };
    var builder =
        AiServices.builder(StreamingAssistant.class)
            .streamingChatModel(model)
            .chatMemoryProvider(memory)
            .contentRetriever(retriever)
            .inputGuardrails(new JudgeGuard(judge(capture)))
            .registerListeners(capture.listeners());
    storingAugmented(builder);
    var assistant = builder.build();

    overlap.run(
        () -> started(assistant.chat(ID, "continue")),
        () -> started(assistant.chat(ID, "continue")));
    model.containing("FACT-FOR-A").onError(new IllegalStateException("A down"));

    assertThat(failedLines()).singleElement().asString().contains("FACT-FOR-A");
    assertThat(memory.unattributedQuestions()).isZero();
  }

  /** A nested service with its own memory on another conversation: each claims its own question. */
  @ParameterizedTest
  @MethodSource("com.integrallis.memory.langchain4j.FailedModelCallTest#modes")
  void aNestedServiceWithItsOwnMemoryClaimsItsOwnQuestion(Mode mode) {
    var capture = capture(mode);
    var judge =
        AiServices.builder(JudgeWithMemory.class)
            .chatModel(new Scripted().fail())
            .chatMemoryProvider(memory)
            .registerListeners(capture.listeners())
            .build();
    InputGuardrail asking =
        new InputGuardrail() {
          @Override
          public InputGuardrailResult validate(UserMessage message) {
            swallow(() -> judge.judge("acme/jordan/judge", "Is this safe?"));
            return success();
          }
        };
    var assistant =
        AiServices.builder(Assistant.class)
            .chatModel(new Scripted().answer("Noted."))
            .chatMemoryProvider(memory)
            .inputGuardrails(asking)
            .registerListeners(capture.listeners())
            .build();

    assistant.chat(ID, "I moved to Lisbon.");

    assertThat(lines()).containsExactly("USER I moved to Lisbon.", "ASSISTANT Noted.");
    assertThat(lines(MemoryScope.of("acme", "jordan").withSession("judge")))
        .containsExactly("USER [failed] Is this safe?");
  }

  // --- Services that do not use this memory (Q3, Q4, Q4b) ----------------------

  @ParameterizedTest
  @MethodSource("com.integrallis.memory.langchain4j.FailedModelCallTest#modes")
  void aServiceWithoutChatMemoryIsWrittenByTheListenerCountedAndWarnedOnce(Mode mode) {
    var capture = capture(mode);
    var ok =
        AiServices.builder(Stateless.class)
            .chatModel(new Scripted().answer("an answer"))
            .registerListeners(capture.listeners())
            .build();
    var bad =
        AiServices.builder(Stateless.class)
            .chatModel(new Scripted().fail())
            .registerListeners(capture.listeners())
            .build();

    ok.chat("remember my name is Jordan");
    swallow(() -> bad.chat("and my dog is Rex"));

    assertThat(lines(DEFAULT))
        .containsExactly(
            "USER remember my name is Jordan",
            "ASSISTANT an answer",
            "USER [failed] and my dog is Rex");
    assertThat(capture.unclaimedInvocations()).isEqualTo(2);
    assertThat(warnings).filteredOn(w -> w.contains("did not add")).hasSize(1);
  }

  @ParameterizedTest
  @MethodSource("com.integrallis.memory.langchain4j.FailedModelCallTest#modes")
  void aServiceWithAnotherMemoryIsWrittenByTheListenerCountedAndWarned(Mode mode) {
    var capture = capture(mode);
    var other = new InMemoryChatMemoryStore();
    var assistant =
        AiServices.builder(Assistant.class)
            .chatModel(new Scripted().answer("an answer"))
            .chatMemoryProvider(
                id ->
                    MessageWindowChatMemory.builder()
                        .id(id)
                        .maxMessages(10)
                        .chatMemoryStore(other)
                        .build())
            .registerListeners(capture.listeners())
            .build();

    assistant.chat(ID, "remember my name is Jordan");

    assertThat(lines()).containsExactly("USER remember my name is Jordan", "ASSISTANT an answer");
    assertThat(capture.unclaimedInvocations()).isEqualTo(1);
  }

  /**
   * Q3: an invocation whose service keeps its history elsewhere is still running on a pooled thread
   * when a user message is added to this memory on that thread outside any invocation. From 1.17.0
   * the request-issued event takes the invocation off the thread before its model call, so that
   * message is no invocation's and is not marked when the invocation fails. 1.6.0 never fires that
   * event: there the invocation stays on the thread until it ends, and the message is taken for its
   * question. Pinned on each line.
   */
  @Test
  void anInvocationWithAnotherMemoryLeftOnAThreadAndAnUnrelatedAdd() throws Exception {
    var capture = capture(ConversationCaptureListener.availableMode());
    var held = new Held();
    var other = new InMemoryChatMemoryStore();
    var assistant =
        AiServices.builder(StreamingAssistant.class)
            .streamingChatModel(held)
            .chatMemoryProvider(
                id ->
                    MessageWindowChatMemory.builder()
                        .id(id)
                        .maxMessages(10)
                        .chatMemoryStore(other)
                        .build())
            .registerListeners(capture.listeners())
            .build();
    var pool = Executors.newSingleThreadExecutor();
    try {
      pool.submit(() -> started(assistant.chat(ID, "question for A"))).get(10, TimeUnit.SECONDS);
      pool.submit(() -> memory.get(ID).add(UserMessage.from("unrelated question")))
          .get(10, TimeUnit.SECONDS);
      held.handlers.getFirst().onError(new IllegalStateException("A down"));
    } finally {
      pool.shutdownNow();
    }

    var requestIssuedExists =
        classExists("dev.langchain4j.observability.api.event.AiServiceRequestIssuedEvent");
    assertThat(lines())
        .contains(
            requestIssuedExists ? "USER unrelated question" : "USER [failed] unrelated question");
  }

  private static boolean classExists(String name) {
    try {
      Class.forName(name);
      return true;
    } catch (ClassNotFoundException absent) {
      return false;
    }
  }

  // --- Asynchronous services (Q3b, 1.23.0) ------------------------------------

  interface AsyncAssistant {
    CompletableFuture<String> chat(
        @MemoryId String conversation, @dev.langchain4j.service.UserMessage String text);
  }

  /**
   * An asynchronous AI service adds its question off its thread, and LangChain4j names no
   * invocation to the memory: its failure is not marked, and that is counted. Nothing is left on
   * the calling thread for an unrelated add to be taken for it.
   */
  @Test
  void anAsynchronousFailureIsCountedUnmarkedAndLeavesNothingOnTheCallingThread() throws Exception {
    Assumptions.assumeTrue(
        ConversationCaptureListener.availableMode() == Mode.INVOCATION_SUMMARY,
        "asynchronous AI services arrived after 1.17");
    var capture = capture(Mode.INVOCATION_SUMMARY);
    var future = new CompletableFuture<ChatResponse>();
    var assistant =
        AiServices.builder(AsyncAssistant.class)
            .chatModel(asyncModel(future))
            .chatMemoryProvider(memory)
            .registerListeners(capture.listeners())
            .build();
    var pool = Executors.newSingleThreadExecutor();
    try {
      var result =
          pool.submit(() -> assistant.chat(ID, "question for A")).get(10, TimeUnit.SECONDS);
      assertThat(pool.submit(() -> memory.turns().onThisThread()).get()).isEmpty();
      future.completeExceptionally(new IllegalStateException("A down"));
      try {
        result.get(5, TimeUnit.SECONDS);
      } catch (Exception expected) {
        // A failed, as scripted.
      }
    } finally {
      pool.shutdownNow();
    }

    assertThat(lines()).containsExactly("USER question for A");
    assertThat(capture.unmarkedFailures()).isEqualTo(1);
  }

  private static ChatModel asyncModel(CompletableFuture<ChatResponse> future) {
    InvocationHandler handler =
        (proxy, method, args) ->
            switch (method.getName()) {
              case "doChatAsync", "chatAsync" -> future;
              case "doChat" -> throw new UnsupportedOperationException();
              case "equals" -> proxy == args[0];
              case "hashCode" -> System.identityHashCode(proxy);
              case "toString" -> "asyncModel";
              default ->
                  method.isDefault() ? InvocationHandler.invokeDefault(proxy, method, args) : null;
            };
    return (ChatModel)
        Proxy.newProxyInstance(
            ChatModel.class.getClassLoader(), new Class<?>[] {ChatModel.class}, handler);
  }

  // --- Tools ------------------------------------------------------------------

  /** A tool the model calls. */
  public static final class Weather {
    @Tool("The weather today")
    public String weather() {
      return "sunny";
    }
  }

  /**
   * A tool-calling loop sees its tool request and result as LangChain4j gave them, execution id
   * included; the transcript keeps the result as a tool turn; a failure after the tool marks the
   * question.
   */
  @ParameterizedTest
  @MethodSource("com.integrallis.memory.langchain4j.FailedModelCallTest#modes")
  void aToolCallingLoopSeesItsMessagesAsGivenAndAFailureAfterItMarksTheQuestion(Mode mode) {
    var model = new Scripted().callTool("call-1", "weather").fail();
    var assistant =
        AiServices.builder(Assistant.class)
            .chatModel(model)
            .chatMemoryProvider(memory)
            .tools(new Weather())
            .registerListeners(capture(mode).listeners())
            .build();

    swallow(() -> assistant.chat(ID, "What's the weather?"));

    var second = model.requests.get(1).messages();
    assertThat(second)
        .anySatisfy(
            m -> {
              assertThat(m).isInstanceOf(ToolExecutionResultMessage.class);
              assertThat(((ToolExecutionResultMessage) m).id()).isEqualTo("call-1");
            });
    assertThat(second).anyMatch(m -> m instanceof AiMessage ai && ai.hasToolExecutionRequests());
    // Every turn the failed invocation added is marked, its tool round as well as its question.
    assertThat(lines())
        .containsExactly(
            "USER [failed] What's the weather?",
            "ASSISTANT [failed] ",
            "TOOL [failed] weather: sunny");
  }

  // --- Concurrency and threads --------------------------------------------------

  @ParameterizedTest
  @MethodSource("com.integrallis.memory.langchain4j.FailedModelCallTest#modes")
  void concurrentInvocationsOnOneConversationEachMarkTheirOwnTurn(Mode mode) throws Exception {
    var model = new Held();
    var assistant = streaming(mode, model);
    var pool = Executors.newFixedThreadPool(4);
    try {
      var calls = new ArrayList<java.util.concurrent.Future<?>>();
      for (var i = 0; i < 8; i++) {
        var text = "question " + i;
        calls.add(
            pool.submit(
                () -> {
                  Held.ASKING.set(text);
                  try {
                    started(assistant.chat(ID, text));
                  } finally {
                    Held.ASKING.remove();
                  }
                }));
      }
      for (var call : calls) {
        call.get(10, TimeUnit.SECONDS);
      }
    } finally {
      pool.shutdownNow();
    }
    for (var i = 0; i < 8; i += 2) {
      model.containing("question " + i).onError(new IllegalStateException("down"));
    }

    assertThat(failedLines())
        .containsExactlyInAnyOrder(
            "USER [failed] question 0",
            "USER [failed] question 2",
            "USER [failed] question 4",
            "USER [failed] question 6");
    assertThat(userLines()).hasSize(8);
  }

  /**
   * After every outcome nothing of the invocation is left on a pooled thread reused for the next
   * call: the raw stack, not a filtered view of it, is inspected.
   */
  @ParameterizedTest
  @MethodSource("com.integrallis.memory.langchain4j.FailedModelCallTest#modes")
  void nothingIsLeftOnAPooledThreadAfterAnyOutcome(Mode mode) throws Exception {
    var capture = capture(mode);
    var held = new Held();
    var stream =
        AiServices.builder(StreamingAssistant.class)
            .streamingChatModel(held)
            .chatMemoryProvider(memory)
            .registerListeners(capture.listeners())
            .build();
    var failing =
        AiServices.builder(Assistant.class)
            .chatModel(new Scripted().fail())
            .chatMemoryProvider(memory)
            .registerListeners(capture.listeners())
            .build();
    var refused =
        AiServices.builder(Assistant.class)
            .chatModel(new Scripted().answer("unused"))
            .chatMemoryProvider(memory)
            .inputGuardrails(new Refuse())
            .registerListeners(capture.listeners())
            .build();
    var pool = Executors.newSingleThreadExecutor();
    try {
      var left = new ArrayList<List<java.util.UUID>>();
      pool.submit(() -> started(stream.chat(ID, "one"))).get(10, TimeUnit.SECONDS);
      held.handlers.getFirst().onCompleteResponse(answer("done"));
      left.add(pool.submit(() -> memory.turns().onThisThread()).get());
      pool.submit(() -> swallow(() -> failing.chat(ID, "two"))).get(10, TimeUnit.SECONDS);
      left.add(pool.submit(() -> memory.turns().onThisThread()).get());
      pool.submit(() -> swallow(() -> refused.chat(ID, "three"))).get(10, TimeUnit.SECONDS);
      left.add(pool.submit(() -> memory.turns().onThisThread()).get());

      assertThat(left).allMatch(List::isEmpty);
    } finally {
      pool.shutdownNow();
    }
  }
}
