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
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.guardrail.OutputGuardrail;
import dev.langchain4j.guardrail.OutputGuardrailResult;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.MemoryId;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * #349, round-2 review of #364: asynchronous AI Services (LangChain4j 1.23.0 adds their messages
 * off the calling thread, so no invocation owns them). Their turns are never marked failed by
 * another invocation's failure (F2), and an asynchronous guardrail removal that hops executors
 * around another invocation's whole run removes only its own answer (C4). Compiled for 1.17.0+
 * (output-guardrail removal); asynchronous services are checked at run time.
 */
class AsyncInvocationTest {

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

  @BeforeEach
  void onlyWithAsynchronousServices() {
    Assumptions.assumeTrue(
        ConversationCaptureListener.availableMode()
            == ConversationCaptureListener.Mode.INVOCATION_SUMMARY,
        "asynchronous AI Services are checked on LangChain4j 1.23.0");
  }

  @AfterEach
  void tearDown() {
    engine.close();
  }

  interface Assistant {
    String chat(@MemoryId String conversation, @dev.langchain4j.service.UserMessage String text);
  }

  interface AsyncAssistant {
    CompletableFuture<String> chat(
        @MemoryId String conversation, @dev.langchain4j.service.UserMessage String text);
  }

  /** A chat model that answers both the synchronous and the asynchronous call. */
  private static ChatModel asyncModel(String text) {
    InvocationHandler handler =
        (proxy, method, args) ->
            switch (method.getName()) {
              case "doChatAsync", "chatAsync" ->
                  CompletableFuture.completedFuture(
                      ChatResponse.builder().aiMessage(AiMessage.from(text)).build());
              case "doChat" -> ChatResponse.builder().aiMessage(AiMessage.from(text)).build();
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

  private List<String> lines() {
    return Lines.of(sessions, SESSION, clock.instant());
  }

  private static final class Blocking implements ChatModel {
    final CountDownLatch entered = new CountDownLatch(1);
    final CountDownLatch release = new CountDownLatch(1);

    @Override
    public ChatResponse doChat(ChatRequest request) {
      entered.countDown();
      try {
        assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      throw new IllegalStateException("model down");
    }
  }

  /**
   * F2: an asynchronous invocation C, with the listener registered, completes while invocation A
   * waits in its model call; A then fails. Only A's question is marked; C's turns, which no
   * invocation owns, are counted as unattributed and kept.
   */
  @Test
  void anAsynchronousInvocationsTurnsAreNotMarkedByAnotherFailure() throws Exception {
    var memory =
        MemoryChatMemoryProvider.builder()
            .sessions(sessions)
            .conversationScoped("acme", "jordan")
            .clock(clock)
            .build();
    var capture =
        ConversationCaptureListener.builder()
            .chatMemory(memory)
            .clock(clock)
            .executor(Runnable::run)
            .build();
    var model = new Blocking();
    var a =
        AiServices.builder(Assistant.class)
            .chatModel(model)
            .chatMemoryProvider(memory)
            .registerListeners(capture.listeners())
            .build();
    var c =
        AiServices.builder(AsyncAssistant.class)
            .chatModel(asyncModel("C's async answer"))
            .chatMemoryProvider(memory)
            .registerListeners(capture.listeners())
            .build();

    var first =
        Thread.ofPlatform()
            .start(
                () -> {
                  try {
                    a.chat(ID, "question A");
                  } catch (RuntimeException expected) {
                    // The outcome under test is what working memory holds.
                  }
                });
    assertThat(model.entered.await(10, TimeUnit.SECONDS)).isTrue();
    assertThat(c.chat(ID, "question C").get(10, TimeUnit.SECONDS)).isEqualTo("C's async answer");
    model.release.countDown();
    first.join();

    assertThat(lines())
        .containsExactly(
            "USER [failed] question A", "USER question C", "ASSISTANT C's async answer");
    assertThat(memory.unattributedQuestions()).isEqualTo(1);
  }

  private static final AtomicBoolean rejected = new AtomicBoolean();

  /** Removes the answer it rejects. */
  public static final class RemoveBad implements OutputGuardrail {
    @Override
    public OutputGuardrailResult validate(AiMessage message) {
      if (message.text() != null && message.text().contains("BAD")) {
        rejected.set(true);
        return fatalWithMessageRemoval("bad");
      }
      return success();
    }

    /** Asynchronous AI Services (1.23.0) call this; it declares no override for older lines. */
    public CompletableFuture<OutputGuardrailResult> validateAsync(
        dev.langchain4j.guardrail.OutputGuardrailRequest request) {
      return CompletableFuture.completedFuture(validate(request));
    }
  }

  /** A tool B calls once. */
  public static final class Weather {
    @Tool("weather")
    public String weather() {
      return "sunny";
    }
  }

  /**
   * C4: asynchronous invocation A's guardrail rejects its answer and removes it, through the
   * memory's asynchronous methods on the provider's executor; invocation B (synchronous, one tool
   * round) runs whole between two of those executor hops. B's question, tool round and answer stay,
   * nothing is stored twice, and only A's rejected answer is hidden; nothing is removed.
   */
  @Test
  void anAsynchronousRemovalAroundAnotherInvocationRemovesOnlyItsAnswer() throws Exception {
    rejected.set(false);
    var hopsAfterRejection = new AtomicInteger();
    var runB = new AtomicReference<Runnable>();
    Executor hopping =
        task -> {
          var hop = rejected.get() ? hopsAfterRejection.incrementAndGet() : 0;
          Thread.ofPlatform()
              .start(
                  () -> {
                    if (hop == 2) {
                      runB.get().run();
                    }
                    task.run();
                  });
        };
    var memory =
        MemoryChatMemoryProvider.builder()
            .sessions(sessions)
            .conversationScoped("acme", "jordan")
            .clock(clock)
            .executor(hopping)
            .build();
    var capture =
        ConversationCaptureListener.builder()
            .chatMemory(memory)
            .clock(clock)
            .executor(Runnable::run)
            .build();
    var history = memory.get(ID);
    for (var i = 0; i < 3; i++) {
      history.add(UserMessage.from("h" + i));
      history.add(AiMessage.from("r" + i));
    }
    var steps = new AtomicInteger();
    ChatModel toolThenAnswer =
        new ChatModel() {
          @Override
          public ChatResponse doChat(ChatRequest request) {
            return steps.getAndIncrement() == 0
                ? ChatResponse.builder()
                    .aiMessage(
                        AiMessage.from(
                            ToolExecutionRequest.builder()
                                .id("b-1")
                                .name("weather")
                                .arguments("{\"city\":\"Lisbon\",\"days\":3}")
                                .build()))
                    .build()
                : ChatResponse.builder().aiMessage(AiMessage.from("B fine")).build();
          }
        };
    var b =
        AiServices.builder(Assistant.class)
            .chatModel(toolThenAnswer)
            .chatMemoryProvider(memory)
            .tools(new Weather())
            .registerListeners(capture.listeners())
            .build();
    runB.set(
        () -> {
          try {
            Thread.ofPlatform().start(() -> b.chat(ID, "question B")).join();
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
        });
    var a =
        AiServices.builder(AsyncAssistant.class)
            .chatModel(asyncModel("BAD for A"))
            .chatMemoryProvider(memory)
            .outputGuardrails(new RemoveBad())
            .registerListeners(capture.listeners())
            .build();

    try {
      a.chat(ID, "question A").get(10, TimeUnit.SECONDS);
    } catch (Exception expected) {
      // The guardrail fails A; the outcome under test is what working memory holds.
    }
    memory.get(ID).messages();

    // B ran whole between the removal's executor hops, or this test proved nothing.
    assertThat(hopsAfterRejection.get()).isGreaterThanOrEqualTo(2);
    assertThat(lines())
        .containsExactly(
            "USER h0",
            "ASSISTANT r0",
            "USER h1",
            "ASSISTANT r1",
            "USER h2",
            "ASSISTANT r2",
            // An asynchronous invocation's failure is not marked (its turns are added off the
            // calling thread, so none is its own); the listener counts it instead.
            "USER question A",
            // The rejected answer is hidden from every later view, never removed.
            "ASSISTANT [hidden] BAD for A",
            "USER question B",
            "ASSISTANT ",
            "TOOL weather: sunny",
            "ASSISTANT B fine");
    assertThat(capture.unmarkedFailures()).isEqualTo(1);
  }
}
