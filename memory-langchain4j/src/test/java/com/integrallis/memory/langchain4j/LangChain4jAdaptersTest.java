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

import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.MemoryGovernor;
import com.integrallis.memory.api.extraction.ExtractedMemory;
import com.integrallis.memory.api.extraction.WorkingMemoryListener;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.core.WorkingMemorySessions;
import com.integrallis.memory.langchain4j.ConversationCaptureListener.Mode;
import com.integrallis.memory.security.SecuredMemoryStore;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ChatMessageType;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.rag.content.retriever.ContentRetriever;
import dev.langchain4j.rag.query.Query;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.store.memory.chat.ChatMemoryStore;
import java.lang.reflect.Method;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * What a LangChain4j application gets: a listener that feeds each AI Service invocation into
 * working memory beside whatever keeps the conversation's history, long-term memory as a {@code
 * ContentRetriever} whose results carry enough metadata to attribute an answer, and, optionally,
 * its {@code ChatMemoryStore} contract over working memory. The capture tests mirror {@code
 * SpringAiAdaptersTest} (capture, scoping, promotion, recall placement) and run through a real
 * {@code AiServices} proxy over a scripted model, in every capture mode the classpath offers.
 */
class LangChain4jAdaptersTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final MemoryScope SESSION = JORDAN.withSession("s1");
  private static final Principal SELF = Principal.user("jordan", "acme");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Clock CLOCK = Clock.fixed(T0, ZoneOffset.UTC);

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
  private final List<String> boundary = new CopyOnWriteArrayList<>();
  private final List<WorkingMemoryListener.Discard> discards = new CopyOnWriteArrayList<>();
  private final WorkingMemorySessions sessions =
      new WorkingMemorySessions(
          new InMemoryDocumentStore(),
          engine,
          new WorkingMemoryListener() {
            @Override
            public void messageAppended(MemoryScope session, MemoryMessage message) {
              boundary.add(
                  session.tenantId()
                      + "/"
                      + session.scopeId()
                      + "/"
                      + session.sessionId().orElse("")
                      + " "
                      + message.role()
                      + " "
                      + message.content());
            }

            @Override
            public void stagedDiscarded(
                MemoryScope session,
                WorkingMemoryListener.Discard reason,
                List<MemoryRecord> discarded) {
              discards.add(reason);
            }
          });
  private final MemoryChatMemoryStore store =
      new MemoryChatMemoryStore(sessions, MemoryChatMemoryStore.defaultScopes("acme", "jordan"));

  /** On the test's clock, so reads at {@code T0} see what it wrote as live. */
  private final MemoryChatMemoryStore clocked =
      new MemoryChatMemoryStore(
          sessions, MemoryChatMemoryStore.defaultScopes("acme", "jordan"), CLOCK);

  @AfterEach
  void tearDown() {
    engine.close();
  }

  /**
   * #520: with append-current-version on, a derived record marked staleSource brings the current
   * successor of its retired source. The retriever keeps it outside the limit (one ranked result,
   * then the appended one) and carries the marks as metadata and beside the text, in the
   * staleSource wording: the derived record is current, not historical, and the successor is a
   * version of its retired source, not of the derived record.
   */
  @Test
  void theRetrieverAnnotatesAnAppendedCurrentVersionAndKeepsItOutsideTheLimit() {
    engine.appendCurrentVersion(true);
    var source = "The replica lags ten minutes.";
    engine.remember(
        MemoryRecord.create(
            "s", JORDAN, MemoryType.SEMANTIC, source, Map.of(), T0.minusSeconds(60)),
        EMBEDDER.embed(source));
    var decision = "Serve reports from the replica.";
    engine.remember(
        MemoryRecord.create(
            "d",
            JORDAN,
            MemoryType.SEMANTIC,
            decision,
            Map.of(
                com.integrallis.memory.api.model.Derivation.DERIVED_FROM_KEY, "s",
                com.integrallis.memory.api.model.Derivation.STALE_SOURCE_KEY, "s"),
            T0.minusSeconds(60)),
        EMBEDDER.embed(decision));
    var corrected = "The replica lags an hour.";
    engine.supersede(
        JORDAN,
        "s",
        null,
        MemoryRecord.create(
            "s2", JORDAN, MemoryType.SEMANTIC, corrected, Map.of(), T0.minusSeconds(30)),
        EMBEDDER.embed(corrected),
        AdmissionSettings.defaults(),
        MemoryGovernor.none(),
        T0.minusSeconds(30),
        "jordan",
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));

    var contents =
        MemoryContentRetriever.builder()
            .store(secured)
            .actingAs(SELF, JORDAN)
            .embedder(EMBEDDER)
            .clock(CLOCK)
            .limit(1)
            .build()
            .retrieve(Query.from("Serve reports"));

    assertThat(contents).hasSize(2);
    var ranked = contents.get(0).textSegment();
    assertThat(ranked.metadata().getString("memoryId")).isEqualTo("d");
    assertThat(ranked.metadata().getString("staleSourceRetired")).isEqualTo("s");
    assertThat(ranked.metadata().getString("staleSourceCurrent")).isEqualTo("s2");
    assertThat(ranked.metadata().getString("currentVersion")).isNull();
    assertThat(ranked.text())
        .isEqualTo(decision + " [derived from retired s; its current version: s2]");
    var appended = contents.get(1).textSegment();
    assertThat(appended.metadata().getString("memoryId")).isEqualTo("s2");
    assertThat(appended.metadata().getString("currentVersionOfSource")).isEqualTo("s");
    assertThat(appended.metadata().getString("currentVersionOfSourceFor")).isEqualTo("d");
    assertThat(appended.metadata().getString("currentVersionOf")).isNull();
    assertThat(appended.text())
        .isEqualTo(corrected + " [current version of s, a retired source of d]");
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
  void stagedMemoriesSurviveTheWindowSlidingPastTheTurnsThatProducedThem() {
    // #294 follow-up: LangChain4j hands the whole window to updateMessages after every message.
    // Replacing the session with it dropped every staged candidate on each slide.
    var window =
        MessageWindowChatMemory.builder()
            .id("acme/jordan/s1")
            .maxMessages(2)
            .chatMemoryStore(clocked)
            .build();
    window.add(UserMessage.from("I prefer window seats."));
    window.add(AiMessage.from("Noted."));
    assertThat(sessions.extractAndStage(SESSION, PREFERENCES, T0)).hasSize(1);

    window.add(UserMessage.from("Book me to Porto."));
    window.add(AiMessage.from("Booked."));

    // The slide happened: the turn the staged memory came from is out of the window.
    assertThat(clocked.getMessages("acme/jordan/s1"))
        .extracting(LangChain4jAdaptersTest::textOf)
        .containsExactly("Book me to Porto.", "Booked.");
    assertThat(sessions.get(SESSION, T0).orElseThrow().staged())
        .extracting(MemoryRecord::content)
        .containsExactly("I prefer window seats.");
    assertThat(discards).isEmpty();
    assertThat(sessions.discards().stagedOverwritten()).isZero();
    var promoted =
        sessions.promote(
            SESSION,
            EMBEDDER,
            AdmissionSettings.defaults(),
            MemoryGovernor.none(),
            T0,
            true,
            com.integrallis.memory.api.provenance.WriteAuthority.AGENT,
            com.integrallis.memory.api.provenance.Trust.REPORTED,
            com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                "test: writes the engine directly"),
            java.util.Map.of());
    assertThat(promoted.admitted()).isEqualTo(1);
  }

  @Test
  void aTurnExtractionConsumedIsNotStagedAgainWhenTheWindowIsSavedAgain() {
    // Keeping the staging area makes re-extraction visible: a turn still in the window must stay
    // consumed across updates, or every update would stage the same candidate again.
    var window =
        MessageWindowChatMemory.builder()
            .id("acme/jordan/s1")
            .maxMessages(4)
            .chatMemoryStore(clocked)
            .build();
    window.add(UserMessage.from("I prefer window seats."));
    window.add(AiMessage.from("Noted."));
    assertThat(sessions.extractAndStage(SESSION, PREFERENCES, T0)).hasSize(1);

    window.add(UserMessage.from("And I prefer aisle seats on trains."));
    window.add(AiMessage.from("Noted too."));

    assertThat(sessions.extractAndStage(SESSION, PREFERENCES, T0))
        .extracting(MemoryRecord::content)
        .containsExactly("And I prefer aisle seats on trains.");
    assertThat(sessions.get(SESSION, T0).orElseThrow().staged())
        .extracting(MemoryRecord::content)
        .containsExactly("I prefer window seats.", "And I prefer aisle seats on trains.");
  }

  @Test
  void deletingTheConversationStillClearsWhatWasStaged() {
    clocked.updateMessages("acme/jordan/s1", List.of(UserMessage.from("I prefer window seats.")));
    sessions.extractAndStage(SESSION, PREFERENCES, T0);

    clocked.deleteMessages("acme/jordan/s1");

    assertThat(sessions.get(SESSION, T0)).isEmpty();
    assertThat(discards).containsExactly(WorkingMemoryListener.Discard.CLEARED);
  }

  /** A multi-tenant store opts into full-scope ids it trusts (#577); the default store refuses. */
  @Test
  void conversationsAreScopedNotGlobal() {
    var store =
        new MemoryChatMemoryStore(
            sessions, MemoryChatMemoryStore.trustedScopeIds("acme", "jordan"));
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
        T0,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));
    engine.admit(
        MemoryRecord.create(
            "m2",
            JORDAN,
            MemoryType.SEMANTIC,
            "Window seats were sold out on the Lisbon flight.",
            Map.of(),
            T0),
        EMBEDDER.embed("Window seats were sold out on the Lisbon flight."),
        AdmissionSettings.defaults(),
        MemoryGovernor.none(),
        T0,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));
    // Distractors in the same segment that share no word with the query, and a memory that does
    // share them but belongs to someone else. With a single memory seeded, a retriever that
    // ignored the query, the limit or the caller's segment returned the same single hit.
    for (var distractor :
        List.of(
            "The office closes at six on Fridays.",
            "Quarterly planning starts in March.",
            "The team lunch is booked for Thursday.")) {
      engine.admit(
          MemoryRecord.create(
              "d" + distractor.length(), JORDAN, MemoryType.SEMANTIC, distractor, Map.of(), T0),
          EMBEDDER.embed(distractor),
          AdmissionSettings.defaults(),
          MemoryGovernor.none(),
          T0,
          com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
              "test: writes the engine directly"));
    }
    engine.admit(
        MemoryRecord.create(
            "kim-seats",
            MemoryScope.of("acme", "kim"),
            MemoryType.SEMANTIC,
            "Kim prefers window seats too.",
            Map.of(),
            T0),
        EMBEDDER.embed("Kim prefers window seats too."),
        AdmissionSettings.defaults(),
        MemoryGovernor.none(),
        T0,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));
    var relevant = List.of("m1", "m2");

    // The limit holds: two memories are relevant, one is asked for.
    var top =
        MemoryContentRetriever.builder()
            .store(secured)
            .actingAs(SELF, JORDAN)
            .embedder(EMBEDDER)
            .limit(1)
            .build()
            .retrieve(Query.from("window seats"));
    assertThat(top)
        .extracting(c -> c.textSegment().metadata().getString("memoryId"))
        .singleElement()
        .isIn(relevant);

    // With room for everything, exactly the relevant memories of the caller's own segment.
    var contents =
        MemoryContentRetriever.builder()
            .store(secured)
            .actingAs(SELF, JORDAN)
            .embedder(EMBEDDER)
            .limit(10)
            .build()
            .retrieve(Query.from("window seats"));
    assertThat(contents)
        .extracting(c -> c.textSegment().metadata().getString("memoryId"))
        .containsExactlyInAnyOrderElementsOf(relevant);

    var segment =
        contents.stream()
            .map(c -> c.textSegment())
            .filter(t -> "m1".equals(t.metadata().getString("memoryId")))
            .findFirst()
            .orElseThrow();
    assertThat(segment.text()).isEqualTo("Jordan prefers window seats.");
    // Not an anonymous chunk: an application can say when it learned this and what kind of
    // memory it is.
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
        T0,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));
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
        T0,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));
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
        T0,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));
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

  // --- Capture ------------------------------------------------------------

  /** An AI Service with a conversation id, as an application with many conversations writes it. */
  interface Assistant {
    String chat(@MemoryId String conversation, @dev.langchain4j.service.UserMessage String text);
  }

  /** An AI Service with no conversation id: LangChain4j names its one conversation "default". */
  interface SingleConversationAssistant {
    String chat(String text);
  }

  /** A model that answers from a script and records what it was asked. */
  private static final class ScriptedModel implements ChatModel {
    private final Deque<Object> script = new ArrayDeque<>();
    private final List<ChatRequest> requests = new ArrayList<>();

    ScriptedModel answering(Object... replies) {
      for (var reply : replies) {
        script.add(reply instanceof String text ? AiMessage.from(text) : reply);
      }
      return this;
    }

    @Override
    public ChatResponse doChat(ChatRequest request) {
      requests.add(request);
      var next = script.poll();
      if (next instanceof RuntimeException failure) {
        throw failure;
      }
      return ChatResponse.builder().aiMessage((AiMessage) next).build();
    }
  }

  /** Holds tasks instead of running them, so a test controls when, and in what order, they run. */
  private static final class HeldExecutor implements Executor {
    private final Deque<Runnable> held = new ArrayDeque<>();

    @Override
    public synchronized void execute(Runnable task) {
      held.add(task);
    }

    synchronized int size() {
      return held.size();
    }

    /** Runs the newest held task first, until none are left, including any they submit. */
    void runAllNewestFirst() {
      while (true) {
        Runnable next;
        synchronized (this) {
          next = held.pollLast();
        }
        if (next == null) {
          return;
        }
        next.run();
      }
    }
  }

  static Stream<Mode> modes() {
    return ConversationCaptureListener.availableMode() == Mode.INVOCATION_SUMMARY
        ? Stream.of(Mode.INVOCATION_SUMMARY, Mode.PER_EVENT)
        : Stream.of(Mode.PER_EVENT);
  }

  private ConversationCaptureListener.Builder capture(Mode mode) {
    return ConversationCaptureListener.builder()
        .sessions(sessions)
        .conversationScoped("acme", "jordan")
        .clock(CLOCK)
        .executor(Runnable::run)
        .mode(mode);
  }

  private static Assistant assistant(ConversationCaptureListener capture, ChatModel model) {
    return AiServices.builder(Assistant.class)
        .chatModel(model)
        // History stays with LangChain4j's own chat memory; the listener only observes.
        .chatMemoryProvider(id -> MessageWindowChatMemory.withMaxMessages(20))
        .registerListeners(capture.listeners())
        .build();
  }

  private List<MemoryMessage> captured(MemoryScope session) {
    return sessions.get(session, T0).map(s -> s.messages()).orElse(List.of());
  }

  @ParameterizedTest
  @MethodSource("modes")
  void eachInvocationLandsInWorkingMemoryAsAUserTurnAndAnAssistantTurn(Mode mode) {
    var capture = capture(mode).build();

    var answer =
        assistant(capture, new ScriptedModel().answering("Noted."))
            .chat("acme/jordan/s1", "I moved to Lisbon.");

    assertThat(answer).isEqualTo("Noted.");
    var messages = captured(SESSION);
    assertThat(messages).hasSize(2);
    assertThat(messages.get(0).role()).isEqualTo(MemoryMessage.Role.USER);
    assertThat(messages.get(0).content()).isEqualTo("I moved to Lisbon.");
    assertThat(messages.get(1).role()).isEqualTo(MemoryMessage.Role.ASSISTANT);
    assertThat(messages.get(1).content()).isEqualTo("Noted.");
    assertThat(capture.failures()).isZero();
  }

  /**
   * The working-memory boundary sees exactly what the Spring AI adapter's capture produces for the
   * same exchange: {@code SpringAiAdaptersTest.captureNotifiesTheWorkingMemoryBoundary} asserts
   * these same lines, so a turn captured through either framework reaches curation identically.
   */
  @ParameterizedTest
  @MethodSource("modes")
  void captureNotifiesTheWorkingMemoryBoundary(Mode mode) {
    var capture = capture(mode).build();

    assistant(capture, new ScriptedModel().answering("Noted."))
        .chat("acme/jordan/s1", "I moved to Lisbon.");

    assertThat(boundary)
        .containsExactly(
            "acme/jordan/s1 USER I moved to Lisbon.", "acme/jordan/s1 ASSISTANT Noted.");
  }

  @ParameterizedTest
  @MethodSource("modes")
  void theRequestItselfIsNotChanged_historyIsLangChain4jsJob(Mode mode) {
    var capture = capture(mode).build();
    var model = new ScriptedModel().answering("Noted.", "Lisbon.");
    var assistant = assistant(capture, model);

    assistant.chat("acme/jordan/s1", "I moved to Lisbon.");
    assistant.chat("acme/jordan/s1", "Where do I live?");

    // Nothing added by the listener: the first request is the user's message alone, and the
    // second carries exactly what LangChain4j's own chat memory kept.
    assertThat(model.requests.get(0).messages()).hasSize(1);
    assertThat(model.requests.get(1).messages())
        .extracting(ChatMessage::type)
        .containsExactly(ChatMessageType.USER, ChatMessageType.AI, ChatMessageType.USER);
    assertThat(captured(SESSION)).hasSize(4);
  }

  // A failed invocation (#296) is FailedModelCallTest's: the user's turn
  // is no longer left unanswered in working memory.

  /** A tool the model calls in the tool-loop test. */
  static final class Weather {
    @Tool("The weather in a city")
    String weather(String city) {
      return "Sunny in " + city;
    }
  }

  @ParameterizedTest
  @MethodSource("modes")
  void aToolLoopRecordsTheAnswerNotTheIntermediateCalls(Mode mode) {
    var capture = capture(mode).build();
    var model =
        new ScriptedModel()
            .answering(
                AiMessage.from(
                    ToolExecutionRequest.builder()
                        .id("call-1")
                        .name("weather")
                        .arguments("{\"city\":\"Lisbon\"}")
                        .build()),
                "It is sunny in Lisbon.");
    var assistant =
        AiServices.builder(Assistant.class)
            .chatModel(model)
            .chatMemoryProvider(id -> MessageWindowChatMemory.withMaxMessages(20))
            .tools(new Weather())
            .registerListeners(capture.listeners())
            .build();

    assistant.chat("acme/jordan/s1", "What is the weather?");

    // Two model calls, one exchange: the tool request and its result belong to the history layer.
    assertThat(model.requests).hasSize(2);
    assertThat(captured(SESSION))
        .extracting(MemoryMessage::content)
        .containsExactly("What is the weather?", "It is sunny in Lisbon.");
  }

  @ParameterizedTest
  @MethodSource("modes")
  void sessionsFollowTheMemoryIdLangChain4jAlreadyUses(Mode mode) {
    // Full-scope ids naming other tenants are an explicit, trusted-ids-only opt-in (#577).
    var capture =
        capture(mode).scopes(MemoryChatMemoryStore.trustedScopeIds("acme", "jordan")).build();
    var model = new ScriptedModel().answering("ok", "ok", "ok", "ok");
    var assistant = assistant(capture, model);

    // With trusted ids the explicit form addresses a tenant and subject directly, so two tenants
    // using the same session name do not collide.
    assistant.chat("acme/jordan/s1", "Jordan's turn.");
    assistant.chat("globex/kim/s1", "Kim's turn.");
    // A plain id becomes a session of the configured tenant and subject.
    assistant.chat("chat-7", "A plain id.");
    // No id at all is LangChain4j's own default conversation.
    AiServices.builder(SingleConversationAssistant.class)
        .chatModel(model)
        .registerListeners(capture.listeners())
        .build()
        .chat("No id.");

    assertThat(captured(SESSION))
        .first()
        .extracting(MemoryMessage::content)
        .isEqualTo("Jordan's turn.");
    assertThat(captured(MemoryScope.of("globex", "kim").withSession("s1")))
        .first()
        .extracting(MemoryMessage::content)
        .isEqualTo("Kim's turn.");
    assertThat(captured(JORDAN.withSession("chat-7")))
        .first()
        .extracting(MemoryMessage::content)
        .isEqualTo("A plain id.");
    assertThat(captured(JORDAN.withSession(ConversationCaptureListener.DEFAULT_CONVERSATION_ID)))
        .first()
        .extracting(MemoryMessage::content)
        .isEqualTo("No id.");
  }

  /**
   * #577: a listener bound to acme/jordan does not write into another tenant's or subject's session
   * named by a full memory id. The invocation is answered (a listener never fails it), nothing
   * lands outside the binding, and the refused write is counted.
   */
  @ParameterizedTest
  @MethodSource("modes")
  void aBoundListenerNeverCapturesIntoAnotherTenantsSession(Mode mode) {
    var capture = capture(mode).build();
    var assistant = assistant(capture, new ScriptedModel().answering("ok", "ok"));

    assertThat(assistant.chat("globex/kim/s1", "Injected into Kim's conversation."))
        .isEqualTo("ok");
    assertThat(assistant.chat("acme/kim/s1", "Injected into Kim's conversation.")).isEqualTo("ok");

    assertThat(captured(MemoryScope.of("globex", "kim").withSession("s1"))).isEmpty();
    assertThat(captured(MemoryScope.of("acme", "kim").withSession("s1"))).isEmpty();
    assertThat(capture.failures()).isPositive();
  }

  @ParameterizedTest
  @MethodSource("modes")
  void theModelsThreadDoesNotWaitForTheWrite(Mode mode) {
    var held = new HeldExecutor();
    var capture = capture(mode).executor(held).build();

    var answer =
        assistant(capture, new ScriptedModel().answering("Noted."))
            .chat("acme/jordan/s1", "I moved to Lisbon.");

    // The call has returned and nothing is written yet: the write is waiting on the executor.
    assertThat(answer).isEqualTo("Noted.");
    assertThat(captured(SESSION)).isEmpty();
    assertThat(capture.idle()).isNotDone();

    held.runAllNewestFirst();

    assertThat(captured(SESSION)).hasSize(2);
    assertThat(capture.idle()).isDone();
  }

  @ParameterizedTest
  @MethodSource("modes")
  void turnsOfOneSessionAreWrittenInTheOrderTheyHappened(Mode mode) {
    var held = new HeldExecutor();
    var capture = capture(mode).executor(held).build();
    var assistant = assistant(capture, new ScriptedModel().answering("one", "two"));

    assistant.chat("acme/jordan/s1", "first");
    assistant.chat("acme/jordan/s1", "second");
    // Writes for one session are chained, so only the oldest is ever runnable.
    assertThat(held.size()).isEqualTo(1);

    // An executor that runs the newest task first cannot reorder a session's turns.
    held.runAllNewestFirst();

    assertThat(captured(SESSION))
        .extracting(MemoryMessage::content)
        .containsExactly("first", "one", "second", "two");
  }

  @ParameterizedTest
  @MethodSource("modes")
  void aFailingCaptureCostsTheTurnNothingAndIsCounted(Mode mode) {
    var unresolvable =
        capture(mode)
            .scopes(
                id -> {
                  throw new IllegalArgumentException("no tenant for " + id);
                })
            .build();
    var rejecting =
        capture(mode)
            .executor(
                task -> {
                  throw new RejectedExecutionException("shut down");
                })
            .build();

    // LangChain4j's registrar rethrows a listener's exception when configured to, so the listener
    // must not throw at all: the answer arrives and the failure is counted rather than lost.
    assertThat(
            assistant(unresolvable, new ScriptedModel().answering("Noted."))
                .chat("acme/jordan/s1", "I moved to Lisbon."))
        .isEqualTo("Noted.");
    assertThat(
            assistant(rejecting, new ScriptedModel().answering("Noted."))
                .chat("acme/jordan/s1", "I moved to Lisbon."))
        .isEqualTo("Noted.");

    assertThat(unresolvable.failures()).isPositive();
    assertThat(rejecting.failures()).isPositive();
    assertThat(captured(SESSION)).isEmpty();
  }

  @ParameterizedTest
  @MethodSource("modes")
  void aCapturedConversationIsPromotableLikeAnyOtherSession(Mode mode) {
    var capture = capture(mode).build();
    assistant(capture, new ScriptedModel().answering("Noted."))
        .chat("acme/jordan/s1", "I prefer window seats.");

    // The payoff over a history store: this is the working-memory tier, so it can be extracted
    // and promoted into long-term memory through admission.
    var staged =
        sessions.extractAndStage(
            SESSION,
            (messages, now) ->
                messages.stream()
                    .filter(m -> m.role() == MemoryMessage.Role.USER)
                    .map(m -> ExtractedMemory.semantic(m.content()))
                    .toList(),
            T0);
    assertThat(staged).hasSize(1);

    var promoted =
        sessions.promote(
            SESSION,
            EMBEDDER,
            AdmissionSettings.defaults(),
            MemoryGovernor.none(),
            T0,
            true,
            com.integrallis.memory.api.provenance.WriteAuthority.AGENT,
            com.integrallis.memory.api.provenance.Trust.REPORTED,
            com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                "test: writes the engine directly"),
            java.util.Map.of());
    assertThat(promoted.admitted()).isEqualTo(1);
  }

  @ParameterizedTest
  @MethodSource("modes")
  void recalledMemoriesFollowTheSystemPromptAndAreNotCapturedAsTheUsersWords(Mode mode) {
    remember("m1", "Jordan prefers window seats when flying.");
    var capture = capture(mode).build();
    var model = new ScriptedModel().answering("A window seat, then.");
    var assistant =
        AiServices.builder(Assistant.class)
            .chatModel(model)
            .chatMemoryProvider(id -> MessageWindowChatMemory.withMaxMessages(20))
            .systemMessageProvider(id -> "You are a travel agent.")
            .contentRetriever(
                MemoryContentRetriever.builder()
                    .store(secured)
                    .actingAs(SELF, JORDAN)
                    .embedder(EMBEDDER)
                    .build())
            .registerListeners(capture.listeners())
            .build();

    assistant.chat("acme/jordan/s1", "window seats");

    // LangChain4j places retrieved content, not this library: its default injector appends it to
    // the user message. The application's system prompt stays first and unchanged, so a cached
    // prefix is left alone, and the user's own words lead the message they are in.
    var sent = model.requests.getFirst().messages();
    assertThat(sent).hasSize(2);
    assertThat(((SystemMessage) sent.get(0)).text()).isEqualTo("You are a travel agent.");
    var augmented = ((UserMessage) sent.get(1)).singleText();
    assertThat(augmented).startsWith("window seats").contains("window seats when flying");
    // What lands in working memory is what the user said, not the memories recalled for it.
    assertThat(captured(SESSION))
        .extracting(MemoryMessage::content)
        .containsExactly("window seats", "A window seat, then.");
  }

  @Test
  void theCaptureModeIsTheBestTheClasspathOffersAndSaysWhichItIs() {
    var summaryOnClasspath =
        type("dev.langchain4j.observability.api.listener.AiServiceInvocationSummaryListener")
            .isPresent();
    var capture = ConversationCaptureListener.builder().sessions(sessions).session(SESSION).build();

    if (summaryOnClasspath) {
      // 1.23.0 and later: one listener, fired once per invocation with every event in order.
      assertThat(capture.mode()).isEqualTo(Mode.INVOCATION_SUMMARY);
      assertThat(capture.listeners()).hasSize(1);
    } else {
      // Below it the per-event listeners carry the same information, and asking for the summary
      // listener is refused rather than silently downgraded.
      assertThat(capture.mode()).isEqualTo(Mode.PER_EVENT);
      assertThatThrownBy(
              () ->
                  ConversationCaptureListener.builder()
                      .sessions(sessions)
                      .session(SESSION)
                      .mode(Mode.INVOCATION_SUMMARY)
                      .build())
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("AiServiceInvocationSummaryListener");
    }
    var perEvent =
        ConversationCaptureListener.builder()
            .sessions(sessions)
            .session(SESSION)
            .mode(Mode.PER_EVENT)
            .build();
    assertThat(perEvent.mode()).isEqualTo(Mode.PER_EVENT);
    assertThat(perEvent.listeners()).hasSize(4);
  }

  @Test
  void byDefaultTheWriteRunsOnAVirtualThreadAndIdleSaysWhenItHasLanded() throws Exception {
    var onVirtual = new CompletableFuture<Boolean>();
    var observed =
        new WorkingMemorySessions(
            new InMemoryDocumentStore(),
            engine,
            new WorkingMemoryListener() {
              @Override
              public void messageAppended(MemoryScope session, MemoryMessage message) {
                onVirtual.complete(Thread.currentThread().isVirtual());
              }
            });
    var capture =
        ConversationCaptureListener.builder()
            .sessions(observed)
            .session(SESSION)
            .clock(CLOCK)
            .build();

    AiServices.builder(SingleConversationAssistant.class)
        .chatModel(new ScriptedModel().answering("Noted."))
        .registerListeners(capture.listeners())
        .build()
        .chat("I moved to Lisbon.");
    capture.idle().get(10, TimeUnit.SECONDS);

    assertThat(onVirtual.get(10, TimeUnit.SECONDS)).isTrue();
    assertThat(observed.get(SESSION, T0).orElseThrow().messages()).hasSize(2);
  }

  private static final com.integrallis.memory.api.extraction.MemoryExtractor PREFERENCES =
      (messages, now) ->
          messages.stream()
              .filter(m -> m.role() == MemoryMessage.Role.USER)
              .filter(m -> m.content().contains("prefer"))
              .map(m -> ExtractedMemory.semantic(m.content()))
              .toList();

  private static String textOf(ChatMessage message) {
    return message instanceof UserMessage user ? user.singleText() : ((AiMessage) message).text();
  }

  private void remember(String id, String content) {
    engine.admit(
        MemoryRecord.create(id, JORDAN, MemoryType.SEMANTIC, content, Map.of(), T0),
        EMBEDDER.embed(content),
        AdmissionSettings.defaults(),
        MemoryGovernor.none(),
        T0,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));
  }

  private static Optional<Class<?>> type(String name) {
    try {
      return Optional.of(Class.forName(name));
    } catch (ClassNotFoundException absent) {
      return Optional.empty();
    }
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
