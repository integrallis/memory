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
import dev.langchain4j.guardrail.OutputGuardrail;
import dev.langchain4j.guardrail.OutputGuardrailResult;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.MemoryId;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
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
import org.junit.jupiter.params.provider.ValueSource;

/**
 * #349, review of #359: LangChain4j treats what {@code ChatMemory.messages()} returns as the whole
 * conversation, so {@code clear()} and {@code set} act on that view, by identity; the view always
 * holds the current exchange and whole tool groups; tool messages are rebuilt faithfully without a
 * cache; and a failed invocation's every turn is marked. Each case is one of the review's probes or
 * one of the operations under a limited window.
 */
class MemoryChatMemoryViewTest {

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

  private ConversationCaptureListener capture(MemoryChatMemoryProvider on) {
    return ConversationCaptureListener.builder()
        .chatMemory(on)
        .clock(clock)
        .executor(Runnable::run)
        .build();
  }

  interface Assistant {
    String chat(@MemoryId String conversation, @dev.langchain4j.service.UserMessage String text);
  }

  interface Briefed {
    @dev.langchain4j.service.SystemMessage("You are a helpful assistant.")
    String chat(@MemoryId String conversation, @dev.langchain4j.service.UserMessage String text);
  }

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

  private static void swallow(Runnable call) {
    try {
      call.run();
    } catch (RuntimeException expected) {
      // The outcome under test is what working memory holds.
    }
  }

  private List<String> lines() {
    return Lines.of(sessions, SESSION, clock.instant(), 40);
  }

  private int staged() {
    return sessions.get(SESSION, clock.instant()).map(s -> s.staged().size()).orElse(0);
  }

  private void stageEverything() {
    sessions.extractAndStage(
        SESSION,
        (messages, now) ->
            messages.stream().map(m -> ExtractedMemory.semantic("fact " + m.content())).toList(),
        clock.instant());
  }

  private static List<String> shape(List<ChatMessage> messages) {
    var out = new ArrayList<String>();
    for (var message : messages) {
      if (message instanceof UserMessage user) {
        var text = user.singleText();
        out.add("U(" + (text.length() > 20 ? text.substring(0, 20) + "..." : text) + ")");
      } else if (message instanceof AiMessage ai) {
        out.add(
            ai.hasToolExecutionRequests()
                ? "AI-tool(" + ai.toolExecutionRequests().getFirst().id() + ")"
                : "AI(" + ai.text() + ")");
      } else if (message instanceof ToolExecutionResultMessage tool) {
        out.add("T(" + tool.id() + ")");
      } else if (message instanceof SystemMessage) {
        out.add("S");
      }
    }
    return out;
  }

  // --- clear() and set() act on the view ------------------------------------------

  /**
   * {@code clear()} with no invocation on the thread hides the whole conversation, inside the
   * window and outside it, and removes nothing; adding objects of an earlier view back shows their
   * turns again. Staged memories stay.
   */
  @Test
  void aDirectClearHidesTheConversationAndAddingObjectsBackShowsThemAgain() {
    var chat = provider(3).get(ID);
    for (var i = 1; i <= 3; i++) {
      chat.add(UserMessage.from("q" + i));
      chat.add(AiMessage.from("a" + i));
    }
    stageEverything();
    var staged = staged();
    var view = chat.messages();
    assertThat(shape(view)).containsExactly("AI(a2)", "U(q3)", "AI(a3)");

    chat.clear();
    assertThat(chat.messages()).isEmpty();
    view.subList(0, 2).forEach(chat::add);

    assertThat(lines())
        .containsExactly(
            "USER [hidden] q1",
            "ASSISTANT [hidden] a1",
            "USER [hidden] q2",
            "ASSISTANT a2",
            "USER q3",
            "ASSISTANT [hidden] a3");
    assertThat(shape(chat.messages())).containsExactly("AI(a2)", "U(q3)");
    assertThat(staged()).isEqualTo(staged);
    assertThat(sessions.discards().stagedCleared()).isZero();
  }

  /**
   * {@code set} keeps the view's instances it is given, hides the ones it is not, puts a
   * replacement right after the message it replaces, and leaves turns outside the view alone.
   * Nothing is removed, and the replaced tool call keeps what was kept for it.
   */
  @Test
  void setReplacesInPlaceWithinTheViewAndLeavesTheRestAlone() {
    var chat = (MemoryChatMemory) provider(4).get(ID);
    chat.add(UserMessage.from("first"));
    chat.add(AiMessage.from("one"));
    chat.add(UserMessage.from("weather?"));
    chat.add(
        AiMessage.from(
            ToolExecutionRequest.builder()
                .id("c1")
                .name("weather")
                .arguments("{\"city\":\"Lisbon\",\"days\":3}")
                .build()));
    chat.add(ToolExecutionResultMessage.from("c1", "weather", "sunny"));
    var view = new ArrayList<>(chat.messages());
    for (var i = 0; i < view.size(); i++) {
      if (view.get(i) instanceof ToolExecutionResultMessage) {
        view.set(i, ToolExecutionResultMessage.from("c1", "weather", "rolled back"));
      }
    }

    chat.set(view);

    assertThat(lines())
        .containsExactly(
            "USER first",
            "ASSISTANT one",
            "USER weather?",
            "ASSISTANT ",
            "TOOL [hidden] weather: sunny",
            "TOOL weather: rolled back");
    var after = chat.messages();
    assertThat(shape(after)).containsExactly("AI(one)", "U(weather?)", "AI-tool(c1)", "T(c1)");
    var request = ((AiMessage) after.get(2)).toolExecutionRequests().getFirst();
    assertThat(request.arguments()).isEqualTo("{\"city\":\"Lisbon\",\"days\":3}");
    assertThat(((ToolExecutionResultMessage) after.get(3)).text()).isEqualTo("rolled back");
  }

  /** The asynchronous {@code setAsync} does the same. */
  @Test
  void setAsyncReplacesInPlaceWithinTheView() throws Exception {
    var chat = (MemoryChatMemory) provider(2).get(ID);
    chat.add(UserMessage.from("first"));
    chat.add(UserMessage.from("second"));
    chat.add(UserMessage.from("third"));
    var view = new ArrayList<>(chat.messages());
    view.set(1, UserMessage.from("third, rephrased"));

    chat.setAsync(view).get(5, TimeUnit.SECONDS);

    assertThat(lines())
        .containsExactly(
            "USER first", "USER second", "USER [hidden] third", "USER third, rephrased");
  }

  // --- The review's probes through AI services --------------------------------------

  /** Removes the answer it rejects, as LangChain4j 1.17.0+ can. */
  public static final class RemoveBad implements OutputGuardrail {
    @Override
    public OutputGuardrailResult validate(AiMessage message) {
      if (message.text() != null && message.text().contains("BAD")) {
        try {
          return (OutputGuardrailResult)
              OutputGuardrail.class
                  .getMethod("fatalWithMessageRemoval", String.class)
                  .invoke(this, "bad answer");
        } catch (ReflectiveOperationException e) {
          throw new IllegalStateException(e);
        }
      }
      return success();
    }
  }

  /**
   * An output guardrail that removes the rejected answer reads the view, clears and adds the rest
   * back: staged memories and turns outside the view stay, the rejected answer is hidden (and
   * failed) at the invocation's outcome, and the failed question is marked; with and without a
   * message limit.
   */
  @ParameterizedTest
  @ValueSource(ints = {0, 3})
  void anOutputGuardrailRemovingTheAnswerKeepsEverythingElse(int maxMessages) {
    try {
      OutputGuardrail.class.getMethod("fatalWithMessageRemoval", String.class);
    } catch (NoSuchMethodException absent) {
      Assumptions.abort("output guardrails remove messages from LangChain4j 1.17.0");
    }
    var memory = provider(maxMessages);
    var model = new Scripted().answer("Lisbon is lovely.").answer("Noted.").answer("BAD answer");
    var assistant =
        AiServices.builder(Assistant.class)
            .chatModel(model)
            .chatMemoryProvider(memory)
            .outputGuardrails(new RemoveBad())
            .registerListeners(capture(memory).listeners())
            .build();
    assistant.chat(ID, "I moved to Lisbon.");
    assistant.chat(ID, "I prefer window seats.");
    stageEverything();
    var staged = staged();

    swallow(() -> assistant.chat(ID, "Book me a flight."));
    // The rejected answer is the failed invocation's: marked failed, and hidden at the outcome.
    assertThat(sessions.get(SESSION, clock.instant()).orElseThrow().contextMessages())
        .extracting(MemoryMessage::content)
        .doesNotContain("BAD answer");

    assertThat(lines())
        .containsExactly(
            "USER I moved to Lisbon.",
            "ASSISTANT Lisbon is lovely.",
            "USER I prefer window seats.",
            "ASSISTANT Noted.",
            "USER [failed] Book me a flight.",
            "ASSISTANT [failed] [hidden] BAD answer");
    assertThat(staged()).isEqualTo(staged);
    assertThat(sessions.discards().stagedCleared()).isZero();
    assertThat(memory.unattributedQuestions()).isZero();
  }

  /** Two tools, called in turn. */
  public static final class Two {
    @Tool("first")
    public String first() {
      return "one";
    }

    @Tool("second")
    public String second() {
      return "two";
    }
  }

  /**
   * 3a: a tool loop longer than the message limit: every request holds the question and whole tool
   * groups, and the oversized view is counted.
   */
  @Test
  void aToolLoopLongerThanTheLimitKeepsTheQuestionAndWholeToolGroups() {
    var memory = provider(4);
    var model = new Scripted().callTool("c1", "first").callTool("c2", "second").answer("done");
    var assistant =
        AiServices.builder(Assistant.class)
            .chatModel(model)
            .chatMemoryProvider(memory)
            .tools(new Two())
            .registerListeners(capture(memory).listeners())
            .build();

    assertThat(assistant.chat(ID, "Do both steps.")).isEqualTo("done");

    assertThat(shape(model.requests.get(2).messages()))
        .containsExactly("U(Do both steps.)", "AI-tool(c1)", "T(c1)", "AI-tool(c2)", "T(c2)");
    assertThat(memory.oversizedWindows()).isPositive();
  }

  /** Returns a 40,000-character document. */
  public static final class BigDoc {
    @Tool("Fetches the document")
    public String fetch() {
      return "x".repeat(40_000);
    }
  }

  /** 3b: a tool result larger than the token budget: the question and the result are sent. */
  @Test
  void aToolResultLargerThanTheBudgetIsSentWithItsQuestion() {
    var memory = provider(0);
    var model = new Scripted().callTool("c1", "fetch").answer("done");
    var assistant =
        AiServices.builder(Briefed.class)
            .chatModel(model)
            .chatMemoryProvider(memory)
            .tools(new BigDoc())
            .registerListeners(capture(memory).listeners())
            .build();

    assistant.chat(ID, "Summarise the document for me.");

    assertThat(shape(model.requests.get(1).messages()))
        .containsExactly("S", "U(Summarise the docume...)", "AI-tool(c1)", "T(c1)");
    assertThat(memory.oversizedWindows()).isPositive();
  }

  /**
   * 3c: a question larger than the token budget. LangChain4j 1.6.0 builds the request from {@code
   * messages()} after adding the question ({@code DefaultAiServices.java:311-312}); later lines
   * append the question to the request themselves. On every line the model gets the question.
   */
  @Test
  void aQuestionLargerThanTheBudgetIsSent() {
    var memory = provider(0);
    var model = new Scripted().answer("ok");
    var assistant =
        AiServices.builder(Assistant.class)
            .chatModel(model)
            .chatMemoryProvider(memory)
            .registerListeners(capture(memory).listeners())
            .build();

    assertThat(assistant.chat(ID, "please read: " + "y".repeat(40_000))).isEqualTo("ok");

    assertThat(shape(model.requests.getFirst().messages()))
        .containsExactly("U(please read: yyyyyyy...)");
  }

  /**
   * Tool messages are rebuilt from what is kept with their turns, not from a cache: every view, and
   * after a restart (a new provider over the same sessions), the tool loop's request and the view
   * carry their execution ids, and a tool result is never cut from its request.
   */
  @Test
  void toolMessagesAreRebuiltFaithfullyWithoutACache() {
    var memory = provider(0);
    var model = new Scripted().callTool("call-1", "first").answer("done");
    var assistant =
        AiServices.builder(Assistant.class)
            .chatModel(model)
            .chatMemoryProvider(memory)
            .tools(new Two())
            .registerListeners(capture(memory).listeners())
            .build();

    assistant.chat(ID, "Do the first step.");

    assertThat(shape(model.requests.get(1).messages()))
        .containsExactly("U(Do the first step.)", "AI-tool(call-1)", "T(call-1)");
    var restarted = provider(0).get(ID);
    assertThat(shape(restarted.messages()))
        .containsExactly("U(Do the first step.)", "AI-tool(call-1)", "T(call-1)", "AI(done)");
  }

  /** The cache probe: a thousand turns later, the tool result still follows its request. */
  @Test
  void aToolResultStillFollowsItsRequestAfterManyTurns() {
    var chat = provider(0).get(ID);
    chat.add(UserMessage.from("weather?"));
    chat.add(
        AiMessage.from(
            ToolExecutionRequest.builder().id("call-7").name("weather").arguments("{}").build()));
    chat.add(ToolExecutionResultMessage.from("call-7", "weather", "sunny"));
    for (var i = 0; i < 1023; i++) {
      chat.add(i % 2 == 0 ? UserMessage.from("u" + i) : AiMessage.from("a" + i));
    }

    var view = chat.messages();
    var results = 0;
    for (var i = 0; i < view.size(); i++) {
      if (view.get(i) instanceof ToolExecutionResultMessage result) {
        results++;
        assertThat(result.id()).isEqualTo("call-7");
        assertThat(view.get(i - 1)).isInstanceOf(AiMessage.class);
        assertThat(((AiMessage) view.get(i - 1)).hasToolExecutionRequests()).isTrue();
      }
    }
    assertThat(results).isEqualTo(1);
  }

  /** Asks again, politely, when an answer is rejected. */
  public static final class Reprompt implements OutputGuardrail {
    @Override
    public OutputGuardrailResult validate(AiMessage message) {
      if (message.text() != null && message.text().contains("BAD")) {
        return reprompt("bad", "Try again, politely.");
      }
      return success();
    }
  }

  /** What one extraction pass is offered. */
  private List<String> extracted() {
    var offered = new ArrayList<String>();
    sessions.extractAndStage(
        SESSION,
        (messages, now) -> {
          messages.forEach(m -> offered.add(m.content()));
          return messages.stream()
              .map(m -> ExtractedMemory.semantic("fact " + m.content()))
              .toList();
        },
        clock.instant());
    return offered;
  }

  /**
   * Owner decision 2026-11-10: an answer an output guardrail rejected is never extracted, also when
   * the reprompt that follows succeeds.
   */
  @Test
  void aRejectedAnswerIsNeverExtractedWhenTheRepromptSucceeds() {
    var memory = provider(0);
    var during = new ArrayList<String>();
    var model = new Scripted().answer("BAD one");
    // An extraction pass while the reprompt's model call is in flight: the invocation has no
    // outcome
    // yet, so none of its turns is offered (round 5); the rejected answer is hidden for good.
    model.steps.add(
        request -> {
          during.addAll(extracted());
          return ChatResponse.builder().aiMessage(AiMessage.from("A polite answer.")).build();
        });
    var assistant =
        AiServices.builder(Assistant.class)
            .chatModel(model)
            .chatMemoryProvider(memory)
            .outputGuardrails(new Reprompt())
            .registerListeners(capture(memory).listeners())
            .build();

    // The invocation succeeds; what it returns differs by line (1.6.0 returns the first answer).
    assistant.chat(ID, "Hello there.");
    assertThat(model.requests).hasSize(2);
    assertThat(during).isEmpty();

    // LangChain4j keeps the rejected answer in memory when the reprompt succeeds (and stores the
    // accepted one nowhere); it is hidden, so neither extracted nor handed back.
    assertThat(lines()).containsExactly("USER Hello there.", "ASSISTANT [hidden] BAD one");
    assertThat(shape(memory.get(ID).messages())).containsExactly("U(Hello there.)");
    // After the outcome the question is offered; the rejected answer never is.
    assertThat(extracted()).containsExactly("Hello there.");
    assertThat(staged()).isPositive();
    assertThat(extracted()).isEmpty();
  }

  /**
   * Owner decision 2026-11-10: turns an application cleared before extraction saw them are never
   * extracted after the clear; turns added after it are.
   */
  @Test
  void anAppClearedConversationIsNeverExtractedAfterTheClear() {
    var chat = provider(0).get(ID);
    chat.add(UserMessage.from("I moved to Lisbon."));
    chat.add(AiMessage.from("Lisbon is lovely."));

    chat.clear();
    chat.add(UserMessage.from("I prefer window seats."));

    assertThat(extracted()).containsExactly("I prefer window seats.");
    assertThat(lines())
        .containsExactly(
            "USER [hidden] I moved to Lisbon.",
            "ASSISTANT [hidden] Lisbon is lovely.",
            "USER I prefer window seats.");
    assertThat(extracted()).isEmpty();
  }

  /**
   * A reprompt, then the model fails: the rejected answer is the failed invocation's too, so the
   * next request carries neither it nor the question.
   */
  @Test
  void aRepromptThenAFailureMarksTheRejectedAnswerToo() {
    var memory = provider(0);
    var model = new Scripted().answer("BAD one").fail();
    var assistant =
        AiServices.builder(Assistant.class)
            .chatModel(model)
            .chatMemoryProvider(memory)
            .outputGuardrails(new Reprompt())
            .registerListeners(capture(memory).listeners())
            .build();
    swallow(() -> assistant.chat(ID, "Hello there."));
    var next = new Scripted().answer("hi");
    var later =
        AiServices.builder(Assistant.class)
            .chatModel(next)
            .chatMemoryProvider(memory)
            .registerListeners(capture(memory).listeners())
            .build();

    later.chat(ID, "Second.");

    assertThat(lines())
        .startsWith("USER [failed] Hello there.", "ASSISTANT [failed] [hidden] BAD one");
    assertThat(shape(next.requests.getFirst().messages())).containsExactly("U(Second.)");
  }

  /** Refuses every question. */
  public static final class Refuse implements InputGuardrail {
    @Override
    public InputGuardrailResult validate(UserMessage message) {
      return failure("refused");
    }
  }

  /** A refused question on a correctly wired service is not counted unclaimed and does not warn. */
  @Test
  void aRefusedQuestionIsNotAMisconfiguration() {
    var memory = provider(0);
    var capture = capture(memory);
    var assistant =
        AiServices.builder(Assistant.class)
            .chatModel(new Scripted().answer("x"))
            .chatMemoryProvider(memory)
            .inputGuardrails(new Refuse())
            .registerListeners(capture.listeners())
            .build();

    swallow(() -> assistant.chat(ID, "pay with 4111"));

    assertThat(capture.unclaimedInvocations()).isZero();
    assertThat(warnings).isEmpty();
    assertThat(lines()).isEmpty();
  }

  /** The view's tool groups are whole: a result never starts the window without its request. */
  @Test
  void theWindowNeverSplitsAToolRequestFromItsResults() {
    var chat = provider(3).get(ID);
    chat.add(UserMessage.from("old"));
    chat.add(
        AiMessage.from(
            ToolExecutionRequest.builder().id("c1").name("first").arguments("{}").build()));
    chat.add(ToolExecutionResultMessage.from("c1", "first", "one"));
    chat.add(AiMessage.from("done"));
    chat.add(UserMessage.from("new"));

    assertThat(shape(chat.messages())).containsExactly("AI(done)", "U(new)");
  }
}
