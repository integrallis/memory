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
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * #524: a save through a store from {@link MemoryChatMemoryProvider#chatMemoryStore()} made after
 * this thread's last read of the conversation came back empty, when another thread has written to
 * the conversation since. Everything is LangChain4j's own: its {@code MessageWindowChatMemory}
 * reads and writes, and the application's window is built from its message types. Run on every line
 * of the CI matrix (1.6.0, 1.17.2, 1.23.0).
 */
class StoreStaleEmptyReadTest {

  private static final MemoryScope SESSION = MemoryScope.of("acme", "jordan").withSession("ez");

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
  private final java.util.concurrent.ExecutorService other = Executors.newSingleThreadExecutor();

  @AfterEach
  void tearDown() throws Exception {
    other.shutdownNow();
    other.awaitTermination(10, TimeUnit.SECONDS);
    engine.close();
  }

  private MessageWindowChatMemory window() {
    return MessageWindowChatMemory.builder()
        .id("ez")
        .maxMessages(20)
        .chatMemoryStore(store)
        .build();
  }

  private List<String> transcript() {
    return sessions.get(SESSION, Instant.now()).map(s -> s.messages()).orElse(List.of()).stream()
        .map(m -> m.role() + " " + m.content())
        .toList();
  }

  /** Another thread's LangChain4j chat memory adds {@code texts}, alternately user and AI. */
  private void otherThreadAdds(String... texts) throws Exception {
    other
        .submit(
            () -> {
              var memory = window();
              for (var i = 0; i < texts.length; i++) {
                memory.add(i % 2 == 0 ? UserMessage.from(texts[i]) : AiMessage.from(texts[i]));
              }
            })
        .get(10, TimeUnit.SECONDS);
  }

  /**
   * The issue's trigger: this thread reads an empty conversation, another writes {@code [q1, a1]},
   * and this thread saves a window the application built of new objects, {@code [q1, a1, q2]}. It
   * was stored as {@code [q1, a1, q1, a1, q2]}.
   */
  @Test
  void anApplicationWindowAfterAStaleEmptyReadDoesNotDuplicateTurnsWrittenMeanwhile()
      throws Exception {
    assertThat(window().messages()).isEmpty();
    otherThreadAdds("q1", "a1");

    store.updateMessages(
        "ez", List.of(UserMessage.from("q1"), AiMessage.from("a1"), UserMessage.from("q2")));

    assertThat(transcript()).containsExactly("USER q1", "ASSISTANT a1", "USER q2");
    assertThat(store.getMessages("ez")).hasSize(3);
  }

  /**
   * #539 review: after an empty read, a window that shares only some words with the turns written
   * meanwhile ({@code [a1, q2]} over {@code [q1, a1]}) does not continue them, so nothing in it is
   * taken for a stored turn: it is appended whole, and nothing stored is evicted. Matching it by
   * words (this PR's first fix) stored {@code [q1, a1, q2]}, and would equally have taken another
   * writer's {@code a1} for this window's own.
   */
  @Test
  void aWindowSharingOnlySomeWordsAfterAStaleEmptyReadIsAppendedWhole() throws Exception {
    assertThat(window().messages()).isEmpty();
    otherThreadAdds("q1", "a1");

    store.updateMessages("ez", List.of(AiMessage.from("a1"), UserMessage.from("q2")));

    assertThat(transcript()).containsExactly("USER q1", "ASSISTANT a1", "ASSISTANT a1", "USER q2");
  }

  /**
   * #539 review: two writers each read the conversation empty, then each saves the same window. The
   * second window does not extend what the first stored, so it cannot be the application's
   * continuation of it: both exchanges are kept, as on main. Merging by words kept one.
   */
  @Test
  void twoWritersSavingTheSameWindowAfterEmptyReadsKeepBothExchanges() throws Exception {
    var barrier = new java.util.concurrent.CyclicBarrier(2);
    var pool = Executors.newFixedThreadPool(2);
    try {
      var saves = new java.util.ArrayList<java.util.concurrent.Future<?>>();
      for (var k = 0; k < 2; k++) {
        saves.add(
            pool.submit(
                () -> {
                  // LangChain4j's own read; the application then saves its window.
                  window().messages();
                  barrier.await(10, TimeUnit.SECONDS);
                  synchronized (this) {
                    store.updateMessages(
                        "ez", List.of(UserMessage.from("hello"), AiMessage.from("hi")));
                  }
                  return null;
                }));
      }
      for (var save : saves) {
        save.get(20, TimeUnit.SECONDS);
      }
    } finally {
      pool.shutdownNow();
    }

    assertThat(transcript())
        .containsExactly("USER hello", "ASSISTANT hi", "USER hello", "ASSISTANT hi");
  }

  /**
   * #539 review: LangChain4j's own {@code MessageWindowChatMemory.set} (1.17.2 on) saves several
   * messages after one read. Two memories that each read the conversation empty and each set the
   * same exchange keep both exchanges.
   */
  @Test
  void twoMessageWindowSetsAfterEmptyReadsKeepBothExchanges() throws Exception {
    java.lang.reflect.Method set;
    try {
      set = MessageWindowChatMemory.class.getMethod("set", Iterable.class);
    } catch (NoSuchMethodException absent) {
      org.junit.jupiter.api.Assumptions.abort("MessageWindowChatMemory.set arrived in 1.17");
      return;
    }
    var barrier = new java.util.concurrent.CyclicBarrier(2);
    var pool = Executors.newFixedThreadPool(2);
    try {
      var saves = new java.util.ArrayList<java.util.concurrent.Future<?>>();
      for (var k = 0; k < 2; k++) {
        saves.add(
            pool.submit(
                () -> {
                  var memory = window();
                  memory.messages();
                  barrier.await(10, TimeUnit.SECONDS);
                  synchronized (this) {
                    set.invoke(memory, List.of(UserMessage.from("hello"), AiMessage.from("hi")));
                  }
                  return null;
                }));
      }
      for (var save : saves) {
        save.get(20, TimeUnit.SECONDS);
      }
    } finally {
      pool.shutdownNow();
    }

    assertThat(transcript())
        .containsExactly("USER hello", "ASSISTANT hi", "USER hello", "ASSISTANT hi");
  }

  /**
   * #539 review: {@code MessageWindowChatMemory.addAsync(List)} (1.20.0 on) reads once and saves
   * the whole list once. Two of them that each read the conversation empty keep both exchanges. The
   * store's asynchronous calls run on the caller's thread here, and both reads complete before
   * either save.
   */
  @Test
  void twoAddAsyncListsAfterEmptyReadsKeepBothExchanges() throws Exception {
    java.lang.reflect.Method addAsync;
    try {
      addAsync = MessageWindowChatMemory.class.getMethod("addAsync", List.class);
    } catch (NoSuchMethodException absent) {
      org.junit.jupiter.api.Assumptions.abort("ChatMemory.addAsync arrived in 1.20");
      return;
    }
    var direct =
        MemoryChatMemoryProvider.builder()
            .sessions(sessions)
            .conversationScoped("acme", "jordan")
            .executor(Runnable::run)
            .build()
            .chatMemoryStore();
    var barrier = new java.util.concurrent.CyclicBarrier(2);
    var gated = new BarrierAfterRead(direct, barrier);
    var callers = Executors.newFixedThreadPool(2);
    try {
      var adds = new java.util.ArrayList<java.util.concurrent.CompletableFuture<?>>();
      for (var k = 0; k < 2; k++) {
        var memory =
            MessageWindowChatMemory.builder()
                .id("ez")
                .maxMessages(20)
                .chatMemoryStore(gated)
                .build();
        adds.add(
            java.util.concurrent.CompletableFuture.supplyAsync(
                    () -> {
                      try {
                        return (java.util.concurrent.CompletableFuture<?>)
                            addAsync.invoke(
                                memory, List.of(UserMessage.from("hello"), AiMessage.from("hi")));
                      } catch (ReflectiveOperationException e) {
                        throw new IllegalStateException(e);
                      }
                    },
                    callers)
                .thenCompose(f -> f));
      }
      java.util.concurrent.CompletableFuture.allOf(
              adds.toArray(java.util.concurrent.CompletableFuture[]::new))
          .get(20, TimeUnit.SECONDS);
    } finally {
      callers.shutdownNow();
    }

    assertThat(transcript())
        .containsExactly("USER hello", "ASSISTANT hi", "USER hello", "ASSISTANT hi");
  }

  /**
   * #539 review: with a single-thread executor for the store's asynchronous calls, two {@code
   * addAsync(List)} calls may make both their (empty) reads on that one thread before either saves.
   * Each read is outstanding until a save takes it, so both exchanges are kept.
   */
  @Test
  void twoAddAsyncListsOnOneStoreThreadKeepBothExchanges() throws Exception {
    java.lang.reflect.Method addAsync;
    try {
      addAsync = MessageWindowChatMemory.class.getMethod("addAsync", List.class);
    } catch (NoSuchMethodException absent) {
      org.junit.jupiter.api.Assumptions.abort("ChatMemory.addAsync arrived in 1.20");
      return;
    }
    var storeThread = Executors.newSingleThreadExecutor();
    var bound =
        MemoryChatMemoryProvider.builder()
            .sessions(sessions)
            .conversationScoped("acme", "jordan")
            .executor(storeThread)
            .build()
            .chatMemoryStore();
    // Both reads are queued on the store thread before either save: hold the thread until both
    // addAsync calls have been made.
    var hold = new java.util.concurrent.CountDownLatch(1);
    storeThread.submit(
        () -> {
          hold.await(10, TimeUnit.SECONDS);
          return null;
        });
    try {
      var adds = new java.util.ArrayList<java.util.concurrent.CompletableFuture<?>>();
      for (var k = 0; k < 2; k++) {
        var memory =
            MessageWindowChatMemory.builder()
                .id("ez")
                .maxMessages(20)
                .chatMemoryStore(bound)
                .build();
        adds.add(
            (java.util.concurrent.CompletableFuture<?>)
                addAsync.invoke(
                    memory, List.of(UserMessage.from("hello " + k), AiMessage.from("hi " + k))));
      }
      hold.countDown();
      java.util.concurrent.CompletableFuture.allOf(
              adds.toArray(java.util.concurrent.CompletableFuture[]::new))
          .get(20, TimeUnit.SECONDS);
    } finally {
      storeThread.shutdownNow();
    }

    assertThat(transcript())
        .containsExactlyInAnyOrder(
            "USER hello 0", "ASSISTANT hi 0", "USER hello 1", "ASSISTANT hi 1");
  }

  /**
   * #539 review B: an asynchronous memory reads on one pooled thread and saves on another. Two
   * {@code addAsync(List)} calls with different exchanges, on an executor that runs each task on a
   * thread of its own, both read the conversation empty: each save is the continuation of an empty
   * read, so both exchanges are kept. A flag on the reading thread was never seen by the saving
   * one, so the second save replaced the first exchange.
   */
  @Test
  void twoAddAsyncListsReadAndSavedOnDifferentThreadsKeepBothExchanges() throws Exception {
    java.lang.reflect.Method addAsync;
    try {
      addAsync = MessageWindowChatMemory.class.getMethod("addAsync", List.class);
    } catch (NoSuchMethodException absent) {
      org.junit.jupiter.api.Assumptions.abort("ChatMemory.addAsync arrived in 1.20");
      return;
    }
    var bound =
        MemoryChatMemoryProvider.builder()
            .sessions(sessions)
            .conversationScoped("acme", "jordan")
            .executor(task -> Thread.ofPlatform().start(task))
            .build()
            .chatMemoryStore();
    var gated = new BarrierAfterRead(bound, new java.util.concurrent.CyclicBarrier(2));
    // Each call is made from a caller thread of its own: when a read completes before the barrier
    // is attached, the barrier waits on the caller's thread.
    var callers = Executors.newFixedThreadPool(2);
    try {
      var adds = new java.util.ArrayList<java.util.concurrent.CompletableFuture<?>>();
      for (var k = 0; k < 2; k++) {
        var memory =
            MessageWindowChatMemory.builder()
                .id("ez")
                .maxMessages(20)
                .chatMemoryStore(gated)
                .build();
        var exchange = List.of(UserMessage.from("hello " + k), AiMessage.from("hi " + k));
        adds.add(
            java.util.concurrent.CompletableFuture.supplyAsync(
                    () -> {
                      try {
                        return (java.util.concurrent.CompletableFuture<?>)
                            addAsync.invoke(memory, exchange);
                      } catch (ReflectiveOperationException e) {
                        throw new IllegalStateException(e);
                      }
                    },
                    callers)
                .thenCompose(f -> f));
      }
      java.util.concurrent.CompletableFuture.allOf(
              adds.toArray(java.util.concurrent.CompletableFuture[]::new))
          .get(20, TimeUnit.SECONDS);
    } finally {
      callers.shutdownNow();
    }

    assertThat(transcript())
        .containsExactlyInAnyOrder(
            "USER hello 0", "ASSISTANT hi 0", "USER hello 1", "ASSISTANT hi 1");
  }

  /**
   * #546: the same as {@link #twoAddAsyncListsReadAndSavedOnDifferentThreadsKeepBothExchanges} on
   * the provider's default executor (a virtual thread per task), as an application gets it. Main
   * kept one exchange ({@code [hello 0, hi 0]} in the #539 review probe).
   */
  @Test
  void twoAddAsyncListsOnTheDefaultExecutorKeepBothExchanges() throws Exception {
    java.lang.reflect.Method addAsync;
    try {
      addAsync = MessageWindowChatMemory.class.getMethod("addAsync", List.class);
    } catch (NoSuchMethodException absent) {
      org.junit.jupiter.api.Assumptions.abort("ChatMemory.addAsync arrived in 1.20");
      return;
    }
    var gated = new BarrierAfterRead(store, new java.util.concurrent.CyclicBarrier(2));
    var callers = Executors.newFixedThreadPool(2);
    try {
      var adds = new java.util.ArrayList<java.util.concurrent.CompletableFuture<?>>();
      for (var k = 0; k < 2; k++) {
        var memory =
            MessageWindowChatMemory.builder()
                .id("ez")
                .maxMessages(20)
                .chatMemoryStore(gated)
                .build();
        var exchange = List.of(UserMessage.from("hello " + k), AiMessage.from("hi " + k));
        adds.add(
            java.util.concurrent.CompletableFuture.supplyAsync(
                    () -> {
                      try {
                        return (java.util.concurrent.CompletableFuture<?>)
                            addAsync.invoke(memory, exchange);
                      } catch (ReflectiveOperationException e) {
                        throw new IllegalStateException(e);
                      }
                    },
                    callers)
                .thenCompose(f -> f));
      }
      java.util.concurrent.CompletableFuture.allOf(
              adds.toArray(java.util.concurrent.CompletableFuture[]::new))
          .get(20, TimeUnit.SECONDS);
    } finally {
      callers.shutdownNow();
    }

    assertThat(transcript())
        .containsExactlyInAnyOrder(
            "USER hello 0", "ASSISTANT hi 0", "USER hello 1", "ASSISTANT hi 1");
  }

  /**
   * #539 review B: whether a save is taken for the continuation of an empty read does not depend on
   * which pooled thread saves it. A thread whose last read of a conversation, long ago, was empty
   * saves the same window to it as a thread with no read at all saves to another: both are stored
   * the same way. "Long ago" is past the time an empty read stays outstanding.
   */
  @Test
  void aSaveDoesNotDependOnTheSavingThreadsReadHistory() throws Exception {
    var clock = new MovableClock();
    var clocked = clockedStore(clock);
    var readEarlier = Executors.newSingleThreadExecutor();
    var neverRead = Executors.newSingleThreadExecutor();
    try {
      for (var id : List.of("k1", "k2")) {
        if (id.equals("k1")) {
          readEarlier.submit(() -> clocked.getMessages(id)).get(10, TimeUnit.SECONDS);
        }
        // The application fills each conversation from its own window, after any read.
        clocked.updateMessages(
            id,
            List.of(
                UserMessage.from("old q"), AiMessage.from("old a"), UserMessage.from("old q2")));
      }
      clock.advance(java.time.Duration.ofMinutes(5));
      var window =
          List.<dev.langchain4j.data.message.ChatMessage>of(
              UserMessage.from("new q"), AiMessage.from("new a"));
      readEarlier.submit(() -> clocked.updateMessages("k1", window)).get(10, TimeUnit.SECONDS);
      neverRead.submit(() -> clocked.updateMessages("k2", window)).get(10, TimeUnit.SECONDS);
    } finally {
      readEarlier.shutdownNow();
      neverRead.shutdownNow();
    }

    assertThat(transcriptOf("k1", clock.instant())).isEqualTo(transcriptOf("k2", clock.instant()));
    assertThat(transcriptOf("k1", clock.instant()))
        .containsExactly("USER new q", "ASSISTANT new a");
  }

  /**
   * #539 re-review: a synchronous save with no read of its own does not take another thread's empty
   * read. Invocation A's chat memory reads the conversation empty and is held there; a thread that
   * made no read saves the application's {@code [w1, w2]}; A then saves {@code [qA]}. That save
   * took A's empty read, so A's own save was taken for a replacement and {@code w1, w2} were lost.
   */
  @Test
  void aSynchronousSaveWithNoReadOfItsOwnLeavesAnotherThreadsEmptyRead() throws Exception {
    var read = new java.util.concurrent.CountDownLatch(1);
    var go = new java.util.concurrent.CountDownLatch(1);
    var holdFirstRead = new java.util.concurrent.atomic.AtomicBoolean(true);
    var held =
        new dev.langchain4j.store.memory.chat.ChatMemoryStore() {
          @Override
          public List<dev.langchain4j.data.message.ChatMessage> getMessages(Object id) {
            var messages = store.getMessages(id);
            if (holdFirstRead.getAndSet(false)) {
              read.countDown();
              try {
                go.await(10, TimeUnit.SECONDS);
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
            }
            return messages;
          }

          @Override
          public void updateMessages(
              Object id, List<dev.langchain4j.data.message.ChatMessage> messages) {
            store.updateMessages(id, messages);
          }

          @Override
          public void deleteMessages(Object id) {
            store.deleteMessages(id);
          }
        };
    var invocationThread = Executors.newSingleThreadExecutor();
    var invocationA =
        invocationThread.submit(
            () ->
                MessageWindowChatMemory.builder()
                    .id("ez")
                    .maxMessages(20)
                    .chatMemoryStore(held)
                    .build()
                    .add(UserMessage.from("qA")));
    assertThat(read.await(10, TimeUnit.SECONDS)).isTrue();
    other
        .submit(
            () -> store.updateMessages("ez", List.of(UserMessage.from("w1"), AiMessage.from("w2"))))
        .get(10, TimeUnit.SECONDS);
    go.countDown();
    try {
      invocationA.get(10, TimeUnit.SECONDS);
    } finally {
      invocationThread.shutdownNow();
    }

    assertThat(transcript()).containsExactly("USER w1", "ASSISTANT w2", "USER qA");
  }

  /**
   * #539 re-review: another writer's window, saved from no read of its own, does not turn this
   * thread's save after its empty read into a replacement: {@code [hello]} after another writer
   * stored {@code [hello, hi]} is this thread's own question, and is appended.
   */
  @Test
  void anotherWritersSaveDoesNotTurnThisThreadsSaveIntoAReplacement() throws Exception {
    assertThat(window().messages()).isEmpty();
    other
        .submit(
            () ->
                store.updateMessages(
                    "ez", List.of(UserMessage.from("hello"), AiMessage.from("hi"))))
        .get(10, TimeUnit.SECONDS);

    store.updateMessages("ez", List.of(UserMessage.from("hello")));

    assertThat(transcript()).containsExactly("USER hello", "ASSISTANT hi", "USER hello");
  }

  /**
   * #539 re-review: empty reads that no save follows (a conversation read and never written, a
   * failed first exchange) do not accumulate without bound, per conversation or in all.
   */
  @Test
  void emptyReadsThatNoSaveFollowsStayBounded() throws Exception {
    try (var readers = Executors.newVirtualThreadPerTaskExecutor()) {
      for (var i = 0; i < 5000; i++) {
        var id = "never-written-" + i;
        readers.submit(() -> store.getMessages(id));
      }
    }
    try (var readers = Executors.newVirtualThreadPerTaskExecutor()) {
      for (var i = 0; i < 2000; i++) {
        readers.submit(() -> store.getMessages("read-often"));
      }
    }

    // The documented caps: 64 per conversation, 4096 in all.
    assertThat(
            provider.outstandingEmptyReads(
                MemoryScope.of("acme", "jordan").withSession("read-often")))
        .isLessThanOrEqualTo(64);
    assertThat(provider.outstandingEmptyReads()).isLessThanOrEqualTo(4096);
  }

  /**
   * #539 re-review: an empty read that no save followed stops counting after a while. A pooled
   * thread read the conversation empty and never saved; another invocation then stored {@code
   * [q1]}; much later the pooled thread saves an application window of new objects. That save is
   * not the continuation of the old read, and replaces the transcript as a save with no read does.
   * The leftover read made it an append.
   */
  @Test
  void anEmptyReadThatNoSaveFollowedExpires() throws Exception {
    var clock = new MovableClock();
    var clocked = clockedStore(clock);
    var pooled = Executors.newSingleThreadExecutor();
    try {
      pooled.submit(() -> clocked.getMessages("ez")).get(10, TimeUnit.SECONDS);
      other
          .submit(
              () ->
                  MessageWindowChatMemory.builder()
                      .id("ez")
                      .maxMessages(20)
                      .chatMemoryStore(clocked)
                      .build()
                      .add(UserMessage.from("q1")))
          .get(10, TimeUnit.SECONDS);
      clock.advance(java.time.Duration.ofMinutes(5));
      pooled
          .submit(() -> clocked.updateMessages("ez", List.of(UserMessage.from("only this"))))
          .get(10, TimeUnit.SECONDS);
    } finally {
      pooled.shutdownNow();
    }

    assertThat(transcriptOf("ez", clock.instant())).containsExactly("USER only this");
  }

  /**
   * #539 third review: a save after an empty read that came long before it (a model call of more
   * than half a minute between the application's read and its save) keeps the turns another writer
   * stored meanwhile, as main does. An expired empty read made it a replacement.
   */
  @Test
  void aSaveLongAfterItsEmptyReadKeepsTurnsWrittenMeanwhile() throws Exception {
    var clock = new MovableClock();
    var clocked = clockedStore(clock);
    assertThat(
            MessageWindowChatMemory.builder()
                .id("ez")
                .maxMessages(20)
                .chatMemoryStore(clocked)
                .build()
                .messages())
        .isEmpty();
    other
        .submit(
            () -> {
              var memory =
                  MessageWindowChatMemory.builder()
                      .id("ez")
                      .maxMessages(20)
                      .chatMemoryStore(clocked)
                      .build();
              memory.add(UserMessage.from("other q"));
              memory.add(AiMessage.from("other a"));
            })
        .get(10, TimeUnit.SECONDS);
    clock.advance(java.time.Duration.ofSeconds(31));

    clocked.updateMessages("ez", List.of(UserMessage.from("my q"), AiMessage.from("my a")));

    assertThat(transcriptOf("ez", clock.instant()))
        .containsExactly("USER other q", "ASSISTANT other a", "USER my q", "ASSISTANT my a");
  }

  /**
   * #539 third review: a burst of first questions on one conversation, every one read empty before
   * any is saved, keeps every question, as main does. A cap on empty reads per conversation turned
   * the saves whose reads it dropped into replacements.
   */
  @Test
  void aBurstOfFirstQuestionsKeepsEveryQuestion() throws Exception {
    var burst = 100;
    var gated = new BarrierAfterRead(store, new java.util.concurrent.CyclicBarrier(burst));
    var askers = Executors.newFixedThreadPool(burst);
    try {
      var asks = new java.util.ArrayList<java.util.concurrent.Future<?>>();
      for (var i = 0; i < burst; i++) {
        var question = "q" + i;
        asks.add(
            askers.submit(
                () ->
                    MessageWindowChatMemory.builder()
                        .id("ez")
                        .maxMessages(500)
                        .chatMemoryStore(gated)
                        .build()
                        .add(UserMessage.from(question))));
      }
      for (var ask : asks) {
        ask.get(30, TimeUnit.SECONDS);
      }
    } finally {
      askers.shutdownNow();
    }

    assertThat(transcript()).hasSize(burst).doesNotHaveDuplicates();
  }

  /**
   * #539 third review: an invocation held between its empty read and its save, while thousands of
   * other conversations are read empty and another invocation stores {@code qB}, keeps {@code qB}
   * when it saves {@code qA}, as main does. A cap on empty reads in all dropped the held one.
   */
  @Test
  void aHeldFirstSaveKeepsAnotherInvocationsQuestionWhateverElseIsRead() throws Exception {
    var held = new HoldFirstRead(store);
    var invocationThread = Executors.newSingleThreadExecutor();
    var invocationA =
        invocationThread.submit(
            () ->
                MessageWindowChatMemory.builder()
                    .id("ez")
                    .maxMessages(50)
                    .chatMemoryStore(held)
                    .build()
                    .add(UserMessage.from("qA")));
    try {
      assertThat(held.read.await(10, TimeUnit.SECONDS)).isTrue();
      try (var readers = Executors.newVirtualThreadPerTaskExecutor()) {
        for (var i = 0; i < 5000; i++) {
          var id = "noise-" + i;
          readers.submit(() -> store.getMessages(id));
        }
      }
      other.submit(() -> window().add(UserMessage.from("qB"))).get(10, TimeUnit.SECONDS);
      held.go.countDown();
      invocationA.get(10, TimeUnit.SECONDS);
    } finally {
      invocationThread.shutdownNow();
    }

    assertThat(transcript()).containsExactly("USER qB", "USER qA");
  }

  /**
   * #539 third review: an asynchronous save does not take a synchronous invocation's empty read.
   * Invocation A reads the conversation empty and is held; an {@code addAsync(List)} on the default
   * executor stores {@code [qB, aB]}; A then saves {@code qA}. All three are kept, as main does.
   */
  @Test
  void anAsynchronousSaveLeavesAHeldSynchronousInvocationsTurnsAlone() throws Exception {
    java.lang.reflect.Method addAsync;
    try {
      addAsync = MessageWindowChatMemory.class.getMethod("addAsync", List.class);
    } catch (NoSuchMethodException absent) {
      org.junit.jupiter.api.Assumptions.abort("ChatMemory.addAsync arrived in 1.20");
      return;
    }
    var held = new HoldFirstRead(store);
    var invocationThread = Executors.newSingleThreadExecutor();
    var invocationA =
        invocationThread.submit(
            () ->
                MessageWindowChatMemory.builder()
                    .id("ez")
                    .maxMessages(50)
                    .chatMemoryStore(held)
                    .build()
                    .add(UserMessage.from("qA")));
    try {
      assertThat(held.read.await(10, TimeUnit.SECONDS)).isTrue();
      ((java.util.concurrent.CompletableFuture<?>)
              addAsync.invoke(window(), List.of(UserMessage.from("qB"), AiMessage.from("aB"))))
          .get(10, TimeUnit.SECONDS);
      held.go.countDown();
      invocationA.get(10, TimeUnit.SECONDS);
    } finally {
      invocationThread.shutdownNow();
    }

    assertThat(transcript()).containsExactly("USER qB", "ASSISTANT aB", "USER qA");
  }

  /** A store whose first read, once made, waits until the test lets it go on. */
  private static final class HoldFirstRead
      implements dev.langchain4j.store.memory.chat.ChatMemoryStore {
    final java.util.concurrent.CountDownLatch read = new java.util.concurrent.CountDownLatch(1);
    final java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
    private final java.util.concurrent.atomic.AtomicBoolean first =
        new java.util.concurrent.atomic.AtomicBoolean(true);
    private final MemoryChatMemoryStore delegate;

    HoldFirstRead(MemoryChatMemoryStore delegate) {
      this.delegate = delegate;
    }

    @Override
    public List<dev.langchain4j.data.message.ChatMessage> getMessages(Object id) {
      var messages = delegate.getMessages(id);
      if (first.getAndSet(false)) {
        read.countDown();
        try {
          go.await(20, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      }
      return messages;
    }

    @Override
    public void updateMessages(Object id, List<dev.langchain4j.data.message.ChatMessage> m) {
      delegate.updateMessages(id, m);
    }

    @Override
    public void deleteMessages(Object id) {
      delegate.deleteMessages(id);
    }
  }

  /** A clock the test moves forward. */
  private static final class MovableClock extends java.time.Clock {
    private volatile Instant now = Instant.now();

    void advance(java.time.Duration by) {
      now = now.plus(by);
    }

    @Override
    public java.time.ZoneId getZone() {
      return java.time.ZoneOffset.UTC;
    }

    @Override
    public java.time.Clock withZone(java.time.ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return now;
    }
  }

  private MemoryChatMemoryStore clockedStore(java.time.Clock clock) {
    return MemoryChatMemoryProvider.builder()
        .sessions(sessions)
        .conversationScoped("acme", "jordan")
        .clock(clock)
        .build()
        .chatMemoryStore();
  }

  private List<String> transcriptOf(String conversation, Instant at) {
    return sessions
        .get(MemoryScope.of("acme", "jordan").withSession(conversation), at)
        .map(s -> s.messages())
        .orElse(List.of())
        .stream()
        .map(m -> m.role() + " " + m.content())
        .toList();
  }

  private List<String> transcriptOf(String conversation) {
    return sessions
        .get(MemoryScope.of("acme", "jordan").withSession(conversation), Instant.now())
        .map(s -> s.messages())
        .orElse(List.of())
        .stream()
        .map(m -> m.role() + " " + m.content())
        .toList();
  }

  /** A store whose reads wait for each other, so concurrent readers all find the same state. */
  private static final class BarrierAfterRead
      implements dev.langchain4j.store.memory.chat.ChatMemoryStore {
    private final MemoryChatMemoryStore delegate;
    private final java.util.concurrent.CyclicBarrier barrier;

    BarrierAfterRead(MemoryChatMemoryStore delegate, java.util.concurrent.CyclicBarrier barrier) {
      this.delegate = delegate;
      this.barrier = barrier;
    }

    private void await() {
      try {
        barrier.await(10, TimeUnit.SECONDS);
      } catch (Exception e) {
        throw new IllegalStateException(e);
      }
    }

    @Override
    public List<dev.langchain4j.data.message.ChatMessage> getMessages(Object id) {
      var read = delegate.getMessages(id);
      await();
      return read;
    }

    @Override
    public void updateMessages(Object id, List<dev.langchain4j.data.message.ChatMessage> m) {
      delegate.updateMessages(id, m);
    }

    @Override
    public void deleteMessages(Object id) {
      delegate.deleteMessages(id);
    }

    // The 1.20.0+ asynchronous seam, an ordinary method on older lines.
    public java.util.concurrent.CompletableFuture<List<dev.langchain4j.data.message.ChatMessage>>
        getMessagesAsync(Object id) {
      return delegate
          .getMessagesAsync(id)
          .thenApply(
              read -> {
                await();
                return read;
              });
    }

    public java.util.concurrent.CompletableFuture<Void> updateMessagesAsync(
        Object id, List<dev.langchain4j.data.message.ChatMessage> m) {
      return delegate.updateMessagesAsync(id, m);
    }
  }

  /**
   * LangChain4j's own first exchange is unchanged: its chat memory reads, finds the conversation
   * empty and saves the one message it added, so a question another invocation stored meanwhile
   * stays, even one with the same words, and the new question is stored as well.
   */
  @Test
  void aFirstExchangeAfterAnEmptyReadStillAppendsItsQuestion() throws Exception {
    assertThat(window().messages()).isEmpty();
    otherThreadAdds("hello");

    store.updateMessages("ez", List.of(UserMessage.from("hello")));

    assertThat(transcript()).containsExactly("USER hello", "USER hello");
  }

  /** The first exchange of a conversation nobody else wrote to is stored as it is. */
  @Test
  void aFirstExchangeOfAnEmptyConversationIsStored() {
    var memory = window();
    memory.add(UserMessage.from("q1"));
    memory.add(AiMessage.from("a1"));

    assertThat(transcript()).containsExactly("USER q1", "ASSISTANT a1");
  }
}
