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

import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.MemoryGovernor;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.core.WorkingMemorySessions;
import com.integrallis.memory.security.SecuredMemoryStore;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ChatMessageType;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.rag.content.retriever.ContentRetriever;
import dev.langchain4j.rag.query.Query;
import dev.langchain4j.store.memory.chat.ChatMemoryStore;
import java.lang.reflect.Method;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * What a LangChain4j application gets: its {@code ChatMemoryStore} contract over working memory,
 * and long-term memory as a {@code ContentRetriever} whose results carry enough metadata to
 * attribute an answer.
 */
class LangChain4jAdaptersTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final Principal SELF = Principal.user("jordan", "acme");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");

  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var vector = new float[8];
          vector[Math.floorMod(text.hashCode(), 8)] = 1;
          return vector;
        }

        @Override
        public int dimension() {
          return 8;
        }
      };

  private final MemoryStore engine =
      new MemoryStore(
          new InMemoryDocumentStore(),
          new BruteForceVectorIndex(8),
          new Bm25TextIndex(),
          RetrievalSettings.defaults());
  private final SecuredMemoryStore secured = SecuredMemoryStore.withDefaults(engine);
  private final WorkingMemorySessions sessions =
      new WorkingMemorySessions(new InMemoryDocumentStore(), engine);
  private final MemoryChatMemoryStore store =
      new MemoryChatMemoryStore(sessions, MemoryChatMemoryStore.defaultScopes("acme", "jordan"));

  @AfterEach
  void tearDown() {
    engine.close();
  }

  @Test
  void theChatMemoryStoreRoundTripsAConversation() {
    store.updateMessages(
        "chat-1", List.of(UserMessage.from("I moved to Lisbon."), AiMessage.from("Noted.")));

    var messages = store.getMessages("chat-1");
    assertThat(messages).hasSize(2);
    assertThat(messages.get(0).type()).isEqualTo(ChatMessageType.USER);
    assertThat(messages.get(1).type()).isEqualTo(ChatMessageType.AI);

    store.deleteMessages("chat-1");
    assertThat(store.getMessages("chat-1")).isEmpty();
  }

  @Test
  void updateReplacesRatherThanAppends() {
    // LangChain4j hands back the whole window after eviction; appending would silently keep what
    // the framework already decided to drop.
    store.updateMessages("chat-1", List.of(UserMessage.from("one"), UserMessage.from("two")));
    store.updateMessages("chat-1", List.of(UserMessage.from("two")));

    assertThat(store.getMessages("chat-1")).hasSize(1);
  }

  @Test
  void conversationsAreScopedNotGlobal() {
    store.updateMessages("acme/jordan/s1", List.of(UserMessage.from("Jordan's turn.")));
    store.updateMessages("globex/kim/s1", List.of(UserMessage.from("Kim's turn.")));

    assertThat(store.getMessages("acme/jordan/s1")).hasSize(1);
    assertThat(store.getMessages("globex/kim/s1")).hasSize(1);
    assertThat(((UserMessage) store.getMessages("acme/jordan/s1").getFirst()).singleText())
        .isEqualTo("Jordan's turn.");
  }

  @Test
  void theRetrieverAnswersWithMemoriesThatCanBeAttributed() {
    engine.admit(
        MemoryRecord.create(
            "m1", JORDAN, MemoryType.SEMANTIC, "Jordan prefers window seats.", Map.of(), T0),
        EMBEDDER.embed("Jordan prefers window seats."),
        AdmissionSettings.defaults(),
        MemoryGovernor.none(),
        T0);
    var retriever =
        MemoryContentRetriever.builder()
            .store(secured)
            .actingAs(SELF, JORDAN)
            .embedder(EMBEDDER)
            .build();

    var contents = retriever.retrieve(Query.from("window seats"));

    assertThat(contents).hasSize(1);
    var segment = contents.getFirst().textSegment();
    assertThat(segment.text()).contains("window seats");
    // Not an anonymous chunk: an application can say when it learned this and what kind of
    // memory it is.
    assertThat(segment.metadata().getString("memoryId")).isEqualTo("m1");
    assertThat(segment.metadata().getString("memoryType")).isEqualTo("semantic");
    assertThat(segment.metadata().getString("recordedAt")).isEqualTo(T0.toString());
    // #59: an asserted memory says so; it carries no computation.
    assertThat(segment.metadata().getString("provenance")).isEqualTo("asserted");
    assertThat(segment.metadata().getString("computation")).isNull();
  }

  @Test
  void anAttestedMemoryNamesItsProvenanceAndComputation() {
    var metadata = new java.util.HashMap<String, String>();
    new com.integrallis.memory.api.provenance.Attestation(
            "memory-builtin/1", "sum", "", "", List.of(), Map.of("a", "2", "b", "3"), "5")
        .putInto(metadata);
    engine.admit(
        MemoryRecord.create(
            "m1", JORDAN, MemoryType.SEMANTIC, "Jordan has 5 window seats booked.", metadata, T0),
        EMBEDDER.embed("Jordan has 5 window seats booked."),
        AdmissionSettings.defaults(),
        MemoryGovernor.none(),
        T0);
    var retriever =
        MemoryContentRetriever.builder()
            .store(secured)
            .actingAs(SELF, JORDAN)
            .embedder(EMBEDDER)
            .build();

    var segment = retriever.retrieve(Query.from("window seats")).getFirst().textSegment();

    assertThat(segment.metadata().getString("provenance")).isEqualTo("attested");
    assertThat(segment.metadata().getString("computation")).isEqualTo("sum");
  }

  @Test
  void aDeniedRetrievalReturnsNothingRatherThanFailingTheCall() {
    engine.admit(
        MemoryRecord.create("m1", JORDAN, MemoryType.SEMANTIC, "Jordan's note.", Map.of(), T0),
        EMBEDDER.embed("Jordan's note."),
        AdmissionSettings.defaults(),
        MemoryGovernor.none(),
        T0);
    var retriever =
        MemoryContentRetriever.builder()
            .store(secured)
            .actingAs(Principal.user("mallory", "globex"), JORDAN)
            .embedder(EMBEDDER)
            .build();

    assertThat(retriever.retrieve(Query.from("note"))).isEmpty();
  }

  /**
   * The asynchronous AI Service path (LangChain4j 1.20.0 and later) calls the store and the
   * retriever through their interfaces' async methods, whose defaults fail with {@code
   * AsyncNotSupportedException}. They are called through the interface here, as the framework calls
   * them, so an adapter that left the defaults in place fails this test. On a line without the
   * async seam (1.17.2) the test asserts the seam is absent, so the matrix records which branch
   * ran.
   */
  @Test
  void theAsyncSeamIsAnsweredThroughTheFrameworkInterface() throws Exception {
    var getAsync = interfaceMethod(ChatMemoryStore.class, "getMessagesAsync", Object.class);
    var updateAsync =
        interfaceMethod(ChatMemoryStore.class, "updateMessagesAsync", Object.class, List.class);
    var deleteAsync = interfaceMethod(ChatMemoryStore.class, "deleteMessagesAsync", Object.class);
    var retrieveAsync = interfaceMethod(ContentRetriever.class, "retrieveAsync", Query.class);
    if (getAsync.isEmpty()) {
      assertThat(updateAsync).isEmpty();
      assertThat(deleteAsync).isEmpty();
      assertThat(retrieveAsync).isEmpty();
      return;
    }

    awaitFuture(
        updateAsync.get().invoke(store, "chat-1", List.of(UserMessage.from("I moved to Lisbon."))));
    assertThat((List<?>) awaitFuture(getAsync.get().invoke(store, "chat-1"))).hasSize(1);
    awaitFuture(deleteAsync.get().invoke(store, "chat-1"));
    assertThat(store.getMessages("chat-1")).isEmpty();

    engine.admit(
        MemoryRecord.create(
            "m1", JORDAN, MemoryType.SEMANTIC, "Jordan prefers window seats.", Map.of(), T0),
        EMBEDDER.embed("Jordan prefers window seats."),
        AdmissionSettings.defaults(),
        MemoryGovernor.none(),
        T0);
    var retriever =
        MemoryContentRetriever.builder()
            .store(secured)
            .actingAs(SELF, JORDAN)
            .embedder(EMBEDDER)
            .build();
    var contents =
        (List<?>) awaitFuture(retrieveAsync.get().invoke(retriever, Query.from("window seats")));
    assertThat(contents).hasSize(1);
  }

  @Test
  void theAsyncMethodsRunOnTheGivenExecutorAndSnapshotTheWindow() throws Exception {
    var ran = new AtomicInteger();
    Executor counting =
        task -> {
          ran.incrementAndGet();
          task.run();
        };
    var counted =
        new MemoryChatMemoryStore(
            sessions,
            MemoryChatMemoryStore.defaultScopes("acme", "jordan"),
            Clock.systemUTC(),
            counting);
    var window = new ArrayList<ChatMessage>(List.of(UserMessage.from("one")));
    var update = counted.updateMessagesAsync("chat-1", window);
    // The caller reusing its list after the call must not change what is stored.
    window.add(UserMessage.from("two"));
    update.get(10, TimeUnit.SECONDS);
    assertThat(counted.getMessagesAsync("chat-1").get(10, TimeUnit.SECONDS)).hasSize(1);
    counted.deleteMessagesAsync("chat-1").get(10, TimeUnit.SECONDS);
    var retriever =
        MemoryContentRetriever.builder()
            .store(secured)
            .actingAs(SELF, JORDAN)
            .embedder(EMBEDDER)
            .executor(counting)
            .build();
    assertThat(retriever.retrieveAsync(Query.from("anything")).get(10, TimeUnit.SECONDS)).isEmpty();

    assertThat(ran).hasValue(4);
    assertThat(store.getMessages("chat-1")).isEmpty();
  }

  @Test
  void theDefaultExecutorIsAVirtualThreadPerCall() throws Exception {
    var onVirtual = new CompletableFuture<Boolean>();
    VirtualThreads.EXECUTOR.execute(() -> onVirtual.complete(Thread.currentThread().isVirtual()));
    assertThat(onVirtual.get(10, TimeUnit.SECONDS)).isTrue();
  }

  private static Optional<Method> interfaceMethod(
      Class<?> type, String name, Class<?>... parameters) {
    try {
      return Optional.of(type.getMethod(name, parameters));
    } catch (NoSuchMethodException absent) {
      return Optional.empty();
    }
  }

  private static Object awaitFuture(Object future) throws Exception {
    return ((CompletableFuture<?>) future).get(10, TimeUnit.SECONDS);
  }
}
