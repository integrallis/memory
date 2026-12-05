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
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.store.memory.chat.ChatMemoryStore;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * #507 review B2: invocations that share one conversation through LangChain4j's own {@code
 * MessageWindowChatMemory} over a store from {@link MemoryChatMemoryProvider#chatMemoryStore()}.
 *
 * <p>Each LangChain4j save is the whole window computed from a read the invocation made earlier, so
 * concurrent invocations save stale windows. A stale window must neither drop another invocation's
 * turn nor bring one back as new, and no turn may be attributed to an invocation that did not add
 * it: an answered question is never marked failed, a failed one always is, and every question and
 * answer is in the transcript exactly once.
 */
class StoreConcurrentSavesTest {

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
  private final MemoryChatMemoryStore store = provider.chatMemoryStore();

  @AfterEach
  void tearDown() {
    engine.close();
  }

  interface Assistant {
    String chat(@MemoryId String conversation, @dev.langchain4j.service.UserMessage String text);
  }

  private static MemoryScope scope(String id) {
    return MemoryScope.of("acme", "jordan").withSession(id);
  }

  private List<String> transcript(String id) {
    return sessions.get(scope(id), Instant.now()).map(s -> s.messages()).orElse(List.of()).stream()
        .map(m -> m.role() + " " + m.content() + (m.isFailed() ? " [failed]" : ""))
        .toList();
  }

  private Assistant assistant(ChatModel model, ChatMemoryStore over) {
    var capture = ConversationCaptureListener.builder().chatMemory(provider).build();
    return AiServices.builder(Assistant.class)
        .chatModel(model)
        .chatMemoryProvider(
            id ->
                MessageWindowChatMemory.builder()
                    .id(id)
                    .maxMessages(1000)
                    .chatMemoryStore(over)
                    .build())
        .registerListeners(capture.listeners())
        .build();
  }

  /** The question the invocation on this thread asks. */
  private static final ThreadLocal<String> ASKING = new ThreadLocal<>();

  /**
   * Deterministic. C reads the empty window and waits; B saves its question and waits in its model
   * call; A reads the window holding B's question and waits. C saves its stale window (without B's
   * question), then A saves its stale window (with B's question) and A's model call fails. B's
   * question is B's, never A's: it stays unfailed and answered, A's alone is marked failed.
   */
  @Test
  void aStaleWindowNeitherDropsNorClaimsAnotherInvocationsQuestion() throws Exception {
    var aRead = new CountDownLatch(1);
    var aGo = new CountDownLatch(1);
    var cRead = new CountDownLatch(1);
    var cGo = new CountDownLatch(1);
    var bInModel = new CountDownLatch(1);
    var bGo = new CountDownLatch(1);
    ChatMemoryStore gated =
        new ChatMemoryStore() {
          @Override
          public List<ChatMessage> getMessages(Object id) {
            var out = store.getMessages(id);
            var name = Thread.currentThread().getName();
            if (name.equals("A") && aRead.getCount() > 0) {
              aRead.countDown();
              await(aGo);
            } else if (name.equals("C") && cRead.getCount() > 0) {
              cRead.countDown();
              await(cGo);
            }
            return out;
          }

          @Override
          public void updateMessages(Object id, List<ChatMessage> messages) {
            store.updateMessages(id, messages);
          }

          @Override
          public void deleteMessages(Object id) {
            store.deleteMessages(id);
          }
        };
    ChatModel model =
        new ChatModel() {
          @Override
          public ChatResponse doChat(ChatRequest request) {
            var name = Thread.currentThread().getName();
            if (name.equals("B")) {
              bInModel.countDown();
              await(bGo);
            }
            if (name.equals("A")) {
              throw new IllegalStateException("model unavailable");
            }
            return ChatResponse.builder().aiMessage(AiMessage.from("answer " + name)).build();
          }
        };
    var service = assistant(model, gated);
    var c = new Thread(() -> call(service, "question C"), "C");
    c.start();
    assertThat(cRead.await(10, TimeUnit.SECONDS)).isTrue();
    var b = new Thread(() -> call(service, "question B"), "B");
    b.start();
    assertThat(bInModel.await(10, TimeUnit.SECONDS)).isTrue();
    var a = new Thread(() -> call(service, "question A"), "A");
    a.start();
    assertThat(aRead.await(10, TimeUnit.SECONDS)).isTrue();
    cGo.countDown();
    c.join(10_000);
    aGo.countDown();
    a.join(10_000);
    bGo.countDown();
    b.join(10_000);

    assertThat(transcript("rz"))
        .containsExactlyInAnyOrder(
            "USER question B",
            "USER question C",
            "ASSISTANT answer C",
            "USER question A [failed]",
            "ASSISTANT answer B");
  }

  private static void await(CountDownLatch latch) {
    try {
      latch.await(10, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  private static void call(Assistant service, String text) {
    try {
      service.chat("rz", text);
    } catch (RuntimeException expected) {
      // the scripted failure
    }
  }

  @Test
  void manyInvocationsOnVirtualThreadsShareConversations() throws Exception {
    concurrently(Executors.newVirtualThreadPerTaskExecutor());
  }

  @Test
  void manyInvocationsOnAFixedPoolShareConversations() throws Exception {
    concurrently(Executors.newFixedThreadPool(4));
  }

  /**
   * 400 invocations over 8 conversations; every third question fails. Each question is in its
   * conversation once, marked failed exactly when its call failed, and each answered one has its
   * answer once.
   */
  private void concurrently(ExecutorService pool) throws Exception {
    ChatModel model =
        new ChatModel() {
          @Override
          public ChatResponse doChat(ChatRequest request) {
            try {
              Thread.sleep(ThreadLocalRandom.current().nextInt(3));
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            }
            // The invocation's own question, set on its (calling) thread: the shared window's last
            // user message may be another invocation's, saved meanwhile.
            var last = ASKING.get();
            if (last.startsWith("FAIL")) {
              throw new IllegalStateException("model unavailable");
            }
            return ChatResponse.builder().aiMessage(AiMessage.from("ok: " + last)).build();
          }
        };
    var service = assistant(model, store);
    var futures = new ArrayList<CompletableFuture<Void>>();
    var errors = new ConcurrentLinkedQueue<String>();
    for (var i = 0; i < 400; i++) {
      var conversation = "c" + (i % 8);
      var text = (i % 3 == 0 ? "FAIL " : "ask ") + i;
      futures.add(
          CompletableFuture.runAsync(
              () -> {
                ASKING.set(text);
                try {
                  service.chat(conversation, text);
                } catch (RuntimeException e) {
                  if (!String.valueOf(e.getMessage()).contains("model unavailable")) {
                    errors.add(e.toString());
                  }
                }
              },
              pool));
    }
    try {
      CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new)).get(120, TimeUnit.SECONDS);
    } finally {
      pool.shutdownNow();
    }
    assertThat(errors).isEmpty();
    for (var c = 0; c < 8; c++) {
      var expected = new ArrayList<String>();
      for (var i = c; i < 400; i += 8) {
        if (i % 3 == 0) {
          expected.add("USER FAIL " + i + " [failed]");
        } else {
          expected.add("USER ask " + i);
          expected.add("ASSISTANT ok: ask " + i);
        }
      }
      assertThat(transcript("c" + c)).as("c" + c).containsExactlyInAnyOrderElementsOf(expected);
    }
  }
}
