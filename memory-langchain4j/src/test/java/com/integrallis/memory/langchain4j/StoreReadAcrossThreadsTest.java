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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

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
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * #507 re-review: a save through a store from {@link MemoryChatMemoryProvider#chatMemoryStore()} on
 * a thread whose own last read of the conversation was another, older call's. The read a window was
 * computed from is recognised by the messages it handed out, whichever thread read and whichever
 * thread saves; a window none of whose messages is recognised is saved as a replacement, never as
 * every message new.
 */
class StoreReadAcrossThreadsTest {

  private final MemoryStore engine =
      new MemoryStore(
          new InMemoryDocumentStore(),
          new BruteForceVectorIndex(8),
          new Bm25TextIndex(),
          RetrievalSettings.defaults());
  private final WorkingMemorySessions sessions =
      new WorkingMemorySessions(new InMemoryDocumentStore(), engine);
  private final List<ExecutorService> pools = new ArrayList<>();

  @AfterEach
  void tearDown() {
    pools.forEach(ExecutorService::shutdownNow);
    engine.close();
  }

  private MemoryChatMemoryProvider provider(java.util.concurrent.Executor executor) {
    return MemoryChatMemoryProvider.builder()
        .sessions(sessions)
        .conversationScoped("acme", "jordan")
        .executor(executor)
        .build();
  }

  private ExecutorService lane() {
    var lane = Executors.newSingleThreadExecutor();
    pools.add(lane);
    return lane;
  }

  private List<String> transcript(String id) {
    return sessions
        .get(MemoryScope.of("acme", "jordan").withSession(id), Instant.now())
        .map(s -> s.messages())
        .orElse(List.of())
        .stream()
        .map(m -> m.role() + " " + m.content())
        .toList();
  }

  /**
   * One call reads on Y and saves on X, where X's own last read was an earlier call's: the save is
   * the change to Y's read, so the transcript gains one turn and loses none.
   */
  @Test
  void aSaveOnAThreadWhoseLastReadWasAnotherCallsIsTheChangeToItsOwnRead() throws Exception {
    var store = provider(Runnable::run).chatMemoryStore();
    var x = lane();
    var y = lane();
    store.updateMessages("as", List.of(UserMessage.from("first q"), AiMessage.from("first a")));
    x.submit(() -> store.getMessages("as")).get();
    var yRead = y.submit(() -> store.getMessages("as")).get();
    var yWindow = new ArrayList<ChatMessage>(yRead);
    yWindow.add(UserMessage.from("second q"));
    y.submit(() -> store.updateMessages("as", yWindow)).get();

    var read = y.submit(() -> store.getMessages("as")).get();
    var window = new ArrayList<ChatMessage>(read);
    window.add(AiMessage.from("second a"));
    x.submit(() -> store.updateMessages("as", window)).get();

    assertThat(transcript("as"))
        .containsExactly(
            "USER first q", "ASSISTANT first a", "USER second q", "ASSISTANT second a");
  }

  /**
   * LangChain4j's own {@code MessageWindowChatMemory.addAsync} (1.20.0+) over the store, with the
   * provider's executor a pool that runs each read and each save on the next of three threads.
   * Forty exchanges are forty user turns and forty answers, in order, as the constructor-built
   * store keeps them.
   */
  @Test
  void messageWindowAddAsyncOnAPoolKeepsEachTurnOnce() throws Exception {
    var lanes = new ExecutorService[] {lane(), lane(), lane()};
    var next = new AtomicInteger();
    var pool =
        new AbstractExecutorService() {
          @Override
          public void execute(Runnable task) {
            lanes[Math.floorMod(next.getAndIncrement(), lanes.length)].execute(task);
          }

          @Override
          public void shutdown() {}

          @Override
          public List<Runnable> shutdownNow() {
            return List.of();
          }

          @Override
          public boolean isShutdown() {
            return false;
          }

          @Override
          public boolean isTerminated() {
            return false;
          }

          @Override
          public boolean awaitTermination(long timeout, TimeUnit unit) {
            return true;
          }
        };
    var store = provider(pool).chatMemoryStore();
    var memory =
        MessageWindowChatMemory.builder().id("mw").maxMessages(1000).chatMemoryStore(store).build();
    java.lang.reflect.Method addAsync;
    try {
      addAsync = memory.getClass().getMethod("addAsync", List.class);
    } catch (NoSuchMethodException absent) {
      addAsync = null;
    }
    assumeTrue(addAsync != null, "MessageWindowChatMemory.addAsync exists from LangChain4j 1.20.0");

    var expected = new ArrayList<String>();
    for (var i = 0; i < 40; i++) {
      ((CompletableFuture<?>) addAsync.invoke(memory, List.of(UserMessage.from("q" + i))))
          .get(10, TimeUnit.SECONDS);
      ((CompletableFuture<?>) addAsync.invoke(memory, List.of(AiMessage.from("a" + i))))
          .get(10, TimeUnit.SECONDS);
      expected.add("USER q" + i);
      expected.add("ASSISTANT a" + i);
    }

    assertThat(transcript("mw")).containsExactlyElementsOf(expected);
  }
}
