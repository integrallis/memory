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

import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.core.WorkingMemorySessions;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.MemoryId;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;

/**
 * #517: under concurrent virtual-thread load (400 invocations over 8 conversations), each question
 * is marked failed exactly when its own invocation failed, on both provider routes: the provider's
 * {@link MemoryChatMemory} and LangChain4j's {@code MessageWindowChatMemory} over the provider's
 * {@link MemoryChatMemoryStore}. Run on every line of the CI matrix (1.6.0, 1.17.2, 1.23.0).
 *
 * <p>The truth is what the application saw: whether its {@code chat} call threw. The model fails an
 * invocation by what that invocation's caller asked it to do (a thread-local set before the call,
 * read on the same thread: a blocking AI Service calls the model on the caller's thread on every
 * supported line), never by the window's last user message. Concurrent invocations of one
 * conversation share its window, so on LangChain4j 1.6.0 the last user message of a request is
 * often another invocation's question; a model that fails on that text fails invocations whose own
 * question is benign, and a check that compares the marks with the question text instead of the
 * call's outcome then reports correct marks as wrong.
 */
class ConcurrentVirtualThreadAttributionTest {

  private static final int INVOCATIONS = 400;
  private static final int CONVERSATIONS = 8;

  /** Whether the caller on this thread wants its model call to fail. */
  private static final ThreadLocal<Boolean> FAIL = ThreadLocal.withInitial(() -> false);

  /** The question the caller on this thread asked. */
  private static final ThreadLocal<String> OWN = new ThreadLocal<>();

  /** How the model decides to fail. */
  enum Failing {
    /** When this invocation's caller asked it to: the outcome follows the invocation. */
    BY_CALLER,
    /**
     * When the request's last user message says FAIL, as the #507 review probe's model did: the
     * outcome follows whichever question the shared window holds last, which on 1.6.0 is often
     * another invocation's. The marks must still follow each call's own outcome.
     */
    BY_LAST_USER_MESSAGE
  }

  enum Route {
    MEMORY_CHAT_MEMORY,
    BOUND_STORE
  }

  interface Assistant {
    String chat(@MemoryId String conversation, @dev.langchain4j.service.UserMessage String text);
  }

  private final MemoryStore engine =
      new MemoryStore(
          new InMemoryDocumentStore(),
          new BruteForceVectorIndex(8),
          new Bm25TextIndex(),
          RetrievalSettings.defaults());
  private final WorkingMemorySessions sessions =
      new WorkingMemorySessions(new InMemoryDocumentStore(), engine);
  private final MemoryChatMemoryProvider provider =
      MemoryChatMemoryProvider.builder()
          .sessions(sessions)
          .conversationScoped("acme", "jordan")
          .build();

  @AfterEach
  void tearDown() {
    engine.close();
  }

  private static MemoryScope scope(String conversation) {
    return MemoryScope.of("acme", "jordan").withSession(conversation);
  }

  /** Requests whose last user message was not their own invocation's question. */
  private final java.util.concurrent.atomic.AtomicInteger foreignLast =
      new java.util.concurrent.atomic.AtomicInteger();

  /** Fails as {@code failing} decides, after a short random pause; else answers. */
  private ChatModel model(Failing failing) {
    return new ChatModel() {
      @Override
      public ChatResponse doChat(ChatRequest request) {
        try {
          Thread.sleep(ThreadLocalRandom.current().nextInt(3));
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
        String last = null;
        for (ChatMessage message : request.messages()) {
          if (message instanceof UserMessage user) {
            last = user.singleText();
          }
        }
        if (!java.util.Objects.equals(last, OWN.get())) {
          foreignLast.incrementAndGet();
        }
        var fail =
            failing == Failing.BY_CALLER ? FAIL.get() : last != null && last.contains("FAIL");
        if (fail) {
          throw new IllegalStateException("model unavailable");
        }
        return ChatResponse.builder().aiMessage(AiMessage.from("ok: " + last)).build();
      }
    };
  }

  private Assistant assistant(Route route, Failing failing) {
    var capture =
        ConversationCaptureListener.builder()
            .chatMemory(provider)
            .mode(ConversationCaptureListener.availableMode())
            .build();
    var builder = AiServices.builder(Assistant.class).chatModel(model(failing));
    if (route == Route.MEMORY_CHAT_MEMORY) {
      builder.chatMemoryProvider(provider);
    } else {
      var store = provider.chatMemoryStore();
      builder.chatMemoryProvider(
          id ->
              MessageWindowChatMemory.builder()
                  .id(id)
                  .maxMessages(1000)
                  .chatMemoryStore(store)
                  .build());
    }
    return builder.registerListeners(capture.listeners()).build();
  }

  static java.util.stream.Stream<org.junit.jupiter.params.provider.Arguments> cases() {
    var cases = new ArrayList<org.junit.jupiter.params.provider.Arguments>();
    for (var route : Route.values()) {
      for (var failing : Failing.values()) {
        cases.add(org.junit.jupiter.params.provider.Arguments.of(route, failing));
      }
    }
    return cases.stream();
  }

  @ParameterizedTest
  @org.junit.jupiter.params.provider.MethodSource("cases")
  void eachQuestionIsMarkedFailedExactlyWhenItsOwnInvocationFailed(Route route, Failing failing)
      throws Exception {
    var assistant = assistant(route, failing);
    var threw = new ConcurrentHashMap<String, Boolean>();
    var unexpected = new ConcurrentHashMap<String, String>();
    var futures = new ArrayList<CompletableFuture<Void>>();
    try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
      for (var i = 0; i < INVOCATIONS; i++) {
        var conversation = "c" + (i % CONVERSATIONS);
        var fail = i % 3 == 0;
        var text = (fail ? "FAIL question " : "question ") + i;
        futures.add(
            CompletableFuture.runAsync(
                () -> {
                  FAIL.set(fail);
                  OWN.set(text);
                  try {
                    assistant.chat(conversation, text);
                    threw.put(text, false);
                  } catch (RuntimeException e) {
                    if (String.valueOf(e.getMessage()).contains("model unavailable")) {
                      threw.put(text, true);
                    } else {
                      unexpected.put(text, e.toString());
                    }
                  } finally {
                    FAIL.remove();
                    OWN.remove();
                  }
                },
                pool));
      }
      CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new)).get(120, TimeUnit.SECONDS);
    }
    // Diagnostic, not asserted: how often the shared window put another question last.
    System.out.println(
        "#517 "
            + route
            + " "
            + failing
            + ": requests whose last user message was another invocation's = "
            + foreignLast.get());
    assertThat(unexpected).as("errors other than the scripted model failure").isEmpty();
    assertThat(threw).hasSize(INVOCATIONS);

    var marked = new java.util.HashMap<String, List<Boolean>>();
    var failedAnswers = new ArrayList<String>();
    for (var c = 0; c < CONVERSATIONS; c++) {
      var transcript =
          sessions.get(scope("c" + c), Instant.now()).map(s -> s.messages()).orElse(List.of());
      for (var turn : transcript) {
        if (turn.role() == MemoryMessage.Role.USER) {
          marked.computeIfAbsent(turn.content(), k -> new ArrayList<>()).add(turn.isFailed());
        } else if (turn.isFailed()) {
          failedAnswers.add(turn.content());
        }
      }
    }
    var answeredButMarkedFailed = new ArrayList<String>();
    var failedButNotMarked = new ArrayList<String>();
    var notStoredOnce = new ArrayList<String>();
    for (Map.Entry<String, Boolean> outcome : threw.entrySet()) {
      var marks = marked.getOrDefault(outcome.getKey(), List.of());
      if (marks.size() != 1) {
        notStoredOnce.add(outcome.getKey() + " x" + marks.size());
        continue;
      }
      if (marks.getFirst() && !outcome.getValue()) {
        answeredButMarkedFailed.add(outcome.getKey());
      }
      if (!marks.getFirst() && outcome.getValue()) {
        failedButNotMarked.add(outcome.getKey());
      }
    }
    assertThat(notStoredOnce).as("questions not stored exactly once").isEmpty();
    assertThat(answeredButMarkedFailed).as("answered but marked failed").isEmpty();
    assertThat(failedButNotMarked).as("failed but not marked").isEmpty();
    assertThat(failedAnswers).as("answers marked failed").isEmpty();
    assertThat(provider.unattributedQuestions()).isZero();
  }
}
