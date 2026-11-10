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

import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.core.WorkingMemorySessions;
import com.integrallis.memory.langchain4j.ConversationCaptureListener.Mode;
import com.integrallis.memory.langchain4j.FailedModelCallTest.Answer;
import com.integrallis.memory.langchain4j.FailedModelCallTest.Failure;
import com.integrallis.memory.langchain4j.FailedModelCallTest.Partial;
import com.integrallis.memory.langchain4j.FailedModelCallTest.ScriptedModel;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.TokenStream;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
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
 * #349: an application that keeps LangChain4j's history window in {@link MemoryChatMemoryStore} has
 * LangChain4j's own {@code ChatMemory} write the user's message into working memory before the
 * model is called, and nothing on that path learns that the call failed. Paired with the store
 * ({@link ConversationCaptureListener.Builder#pairedWith}), the capture listener, which is told of
 * the failure, marks the store's copy of the turn failed, and writes no second copy of anything the
 * store wrote.
 *
 * <p>Every test drives a real {@code AiServices} proxy whose chat memory is a {@code
 * MessageWindowChatMemory} over the store, in every capture mode the classpath offers, and reads
 * working memory itself.
 */
class PairedChatMemoryStoreTest {

  private static final MemoryScope SESSION = MemoryScope.of("acme", "jordan").withSession("s1");
  private static final String ID = "acme/jordan/s1";
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Clock CLOCK = Clock.fixed(T0, ZoneOffset.UTC);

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
          sessions, MemoryChatMemoryStore.defaultScopes("acme", "jordan"), CLOCK, Runnable::run);

  private final Logger storeLog = Logger.getLogger(MemoryChatMemoryStore.class.getName());
  private final List<LogRecord> warnings = new ArrayList<>();
  private final Handler recorder =
      new Handler() {
        @Override
        public void publish(LogRecord record) {
          if (record.getLevel().intValue() >= Level.WARNING.intValue()) {
            warnings.add(record);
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

  // --- Fixtures -------------------------------------------------------------

  interface Assistant {
    String chat(@MemoryId String conversation, @dev.langchain4j.service.UserMessage String text);
  }

  interface StreamingAssistant {
    TokenStream chat(
        @MemoryId String conversation, @dev.langchain4j.service.UserMessage String text);
  }

  /** No conversation id and no chat memory: the store is never reached. */
  interface Stateless {
    String chat(String text);
  }

  private ConversationCaptureListener paired(Mode mode) {
    return ConversationCaptureListener.builder()
        .pairedWith(store)
        .clock(CLOCK)
        .executor(Runnable::run)
        .mode(mode)
        .build();
  }

  private MessageWindowChatMemory window(Object id) {
    return MessageWindowChatMemory.builder().id(id).maxMessages(20).chatMemoryStore(store).build();
  }

  private Assistant assistant(ConversationCaptureListener capture, ScriptedModel model) {
    var builder =
        AiServices.builder(Assistant.class)
            .chatModel(model.blocking())
            .chatMemoryProvider(this::window);
    if (capture != null) {
      builder.registerListeners(capture.listeners());
    }
    return builder.build();
  }

  private StreamingAssistant streaming(ConversationCaptureListener capture, ScriptedModel model) {
    return AiServices.builder(StreamingAssistant.class)
        .streamingChatModel(model.streaming())
        .chatMemoryProvider(this::window)
        .registerListeners(capture.listeners())
        .build();
  }

  private static String drain(TokenStream stream) throws Throwable {
    var done = new CompletableFuture<String>();
    stream
        .onPartialResponse(token -> {})
        .onCompleteResponse(response -> done.complete(response.aiMessage().text()))
        .onError(done::completeExceptionally)
        .start();
    try {
      return done.get(10, TimeUnit.SECONDS);
    } catch (ExecutionException failed) {
      throw failed.getCause();
    }
  }

  /** The whole transcript, failed turns marked. */
  private List<String> lines() {
    return lines(SESSION);
  }

  private List<String> lines(MemoryScope session) {
    return sessions
        .get(session, T0)
        .map(
            s ->
                s.messages().stream()
                    .map(m -> m.role() + (m.isFailed() ? " [failed] " : " ") + m.content())
                    .toList())
        .orElse(List.of());
  }

  /** What working memory hands back as conversation. */
  private List<String> context() {
    return sessions
        .get(SESSION, T0)
        .map(s -> s.contextMessages().stream().map(m -> m.role() + " " + m.content()).toList())
        .orElse(List.of());
  }

  private static List<String> userTexts(ChatRequest request) {
    var texts = new ArrayList<String>();
    for (ChatMessage message : request.messages()) {
      if (message instanceof UserMessage user) {
        texts.add(user.singleText());
      }
    }
    return texts;
  }

  // --- A failed call ---------------------------------------------------------

  @ParameterizedTest
  @MethodSource("com.integrallis.memory.langchain4j.FailedModelCallTest#modes")
  void aFailedBlockingCallMarksTheStoresTurnFailed(Mode mode) {
    var down = new IllegalStateException("model down");
    var assistant = assistant(paired(mode), new ScriptedModel().then(new Failure(down)));

    assertThatThrownBy(() -> assistant.chat(ID, "I moved to Lisbon.")).isSameAs(down);

    assertThat(lines()).containsExactly("USER [failed] I moved to Lisbon.");
    assertThat(context()).isEmpty();
    assertThat(store.getMessages(ID)).isEmpty();
    assertThat(warnings).isEmpty();
  }

  @ParameterizedTest
  @MethodSource("com.integrallis.memory.langchain4j.FailedModelCallTest#modes")
  void aStreamThatFailsBeforeAnyTokenMarksTheStoresTurnFailed(Mode mode) {
    var down = new IllegalStateException("model down");
    var assistant = streaming(paired(mode), new ScriptedModel().then(new Failure(down)));

    assertThatThrownBy(() -> drain(assistant.chat(ID, "I moved to Lisbon."))).isSameAs(down);

    assertThat(lines()).containsExactly("USER [failed] I moved to Lisbon.");
    assertThat(context()).isEmpty();
    assertThat(warnings).isEmpty();
  }

  @ParameterizedTest
  @MethodSource("com.integrallis.memory.langchain4j.FailedModelCallTest#modes")
  void aStreamThatFailsMidAnswerMarksTheStoresTurnFailedAndKeepsNoPartialAnswer(Mode mode) {
    var cut = new IllegalStateException("connection reset");
    var assistant =
        streaming(
            paired(mode),
            new ScriptedModel().then(new Partial(List.of("You moved ", "to Lis"), cut)));

    assertThatThrownBy(() -> drain(assistant.chat(ID, "I moved to Lisbon."))).isSameAs(cut);

    assertThat(lines()).containsExactly("USER [failed] I moved to Lisbon.");
    assertThat(context()).isEmpty();
  }

  /**
   * The listener hands its other writes to an executor, so they may land after the store's. Holding
   * them until the invocation has returned is the latest they can land; neither the outcome nor the
   * next request may depend on it.
   */
  @ParameterizedTest
  @MethodSource("com.integrallis.memory.langchain4j.FailedModelCallTest#modes")
  void theOutcomeDoesNotDependOnWhenTheListenersWritesLand(Mode mode) {
    var held = new ArrayList<Runnable>();
    var capture =
        ConversationCaptureListener.builder()
            .pairedWith(store)
            .clock(CLOCK)
            .executor(held::add)
            .mode(mode)
            .build();
    var model =
        new ScriptedModel()
            .then(new Failure(new IllegalStateException("model down")))
            .then(new Answer("Noted."));
    var assistant = assistant(capture, model);

    assertThatThrownBy(() -> assistant.chat(ID, "I moved to Lisbon.")).hasMessage("model down");
    assistant.chat(ID, "I prefer window seats.");

    // The failed question is marked before the failure reaches the caller, so the next request
    // does not carry it as history, however late the listener's other writes land.
    assertThat(userTexts(model.requests.get(1))).containsExactly("I prefer window seats.");
    while (!held.isEmpty()) {
      held.removeFirst().run();
    }

    assertThat(lines())
        .containsExactly(
            "USER [failed] I moved to Lisbon.", "USER I prefer window seats.", "ASSISTANT Noted.");
  }

  /**
   * The case pairing cannot cover, pinned so a change in it is seen. Below LangChain4j 1.23.0 a
   * stream started with {@code ignoreErrors()} fires no error event, so nothing tells the listener
   * the call failed, and the store has written the question unmarked. Unpaired capture writes the
   * turn marked failed at the start and unmarks it on completion; paired, the store's copy is the
   * one LangChain4j reads back as history, so it cannot be written marked failed (it would leave
   * the question out of the request the model is sent). From 1.23.0 the error event fires and the
   * turn is marked.
   */
  @ParameterizedTest
  @MethodSource("com.integrallis.memory.langchain4j.FailedModelCallTest#modes")
  void anUnreportedStreamFailureIsMarkedOnlyWhereLangChain4jReportsIt(Mode mode) {
    var cut = new IllegalStateException("connection reset");
    var assistant =
        streaming(paired(mode), new ScriptedModel().then(new Partial(List.of("You moved"), cut)));

    assistant.chat(ID, "I moved to Lisbon.").onPartialResponse(token -> {}).ignoreErrors().start();

    var reported = ConversationCaptureListener.availableMode() == Mode.INVOCATION_SUMMARY;
    assertThat(lines())
        .containsExactly(reported ? "USER [failed] I moved to Lisbon." : "USER I moved to Lisbon.");
  }

  // --- No double writing ----------------------------------------------------

  @ParameterizedTest
  @MethodSource("com.integrallis.memory.langchain4j.FailedModelCallTest#modes")
  void aCompletedCallIsInWorkingMemoryOnceNotOncePerWriter(Mode mode) throws Throwable {
    var blocking = assistant(paired(mode), new ScriptedModel().then(new Answer("Noted.")));
    var stream =
        streaming(paired(mode), new ScriptedModel().then(new Partial(List.of("Ok", "."), null)));

    blocking.chat(ID, "I moved to Lisbon.");
    assertThat(drain(stream.chat(ID, "I prefer window seats."))).isEqualTo("Ok.");

    assertThat(lines())
        .containsExactly(
            "USER I moved to Lisbon.",
            "ASSISTANT Noted.",
            "USER I prefer window seats.",
            "ASSISTANT Ok.");
    assertThat(warnings).isEmpty();
  }

  /**
   * After a failure the next turn's history leaves the failed question out, and asking it again is
   * a new turn that is answered: it is neither merged into the failed copy nor hidden from the
   * model.
   */
  @ParameterizedTest
  @MethodSource("com.integrallis.memory.langchain4j.FailedModelCallTest#modes")
  void askingAgainAfterAFailureIsANewAnsweredTurn(Mode mode) {
    var model =
        new ScriptedModel()
            .then(new Failure(new IllegalStateException("model down")))
            .then(new Answer("Noted."));
    var assistant = assistant(paired(mode), model);

    assertThatThrownBy(() -> assistant.chat(ID, "I moved to Lisbon.")).hasMessage("model down");
    assistant.chat(ID, "I moved to Lisbon.");

    assertThat(userTexts(model.requests.get(1))).containsExactly("I moved to Lisbon.");
    assertThat(lines())
        .containsExactly(
            "USER [failed] I moved to Lisbon.", "USER I moved to Lisbon.", "ASSISTANT Noted.");
    assertThat(context()).containsExactly("USER I moved to Lisbon.", "ASSISTANT Noted.");
  }

  /**
   * A service that keeps no chat memory never reaches the store, and a paired listener writes no
   * turn of its own (#349, third review): the words it hears are the question before input
   * guardrails, which may have rewritten them before memory. Pair the listener only with the store
   * its service keeps history in; for a service without chat memory, use an unpaired listener.
   */
  @ParameterizedTest
  @MethodSource("com.integrallis.memory.langchain4j.FailedModelCallTest#modes")
  void aPairedListenerWritesNothingForAServiceThatNeverReachesTheStore(Mode mode) {
    var capture = paired(mode);
    var assistant =
        AiServices.builder(Stateless.class)
            .chatModel(
                new ScriptedModel()
                    .then(new Failure(new IllegalStateException("model down")))
                    .then(new Answer("Noted."))
                    .blocking())
            .registerListeners(capture.listeners())
            .build();

    assertThatThrownBy(() -> assistant.chat("I moved to Lisbon.")).hasMessage("model down");
    assistant.chat("I prefer window seats.");

    var session =
        MemoryScope.of("acme", "jordan")
            .withSession(ConversationCaptureListener.DEFAULT_CONVERSATION_ID);
    assertThat(lines(session)).isEmpty();
  }

  // --- The warning ----------------------------------------------------------

  @Test
  void theStoreWithoutAPairedListenerWarnsOnce() {
    var assistant =
        assistant(null, new ScriptedModel().then(new Answer("Noted.")).then(new Answer("Ok.")));

    assistant.chat(ID, "I moved to Lisbon.");
    assistant.chat(ID, "I prefer window seats.");

    assertThat(warnings).hasSize(1);
    assertThat(warnings.getFirst().getMessage()).contains("ConversationCaptureListener", "#349");
  }

  /** Pairing is checked where it matters: a paired listener left off the AI service is no pair. */
  @Test
  void aPairedListenerNotRegisteredOnTheServiceStillWarnsOnce() {
    paired(ConversationCaptureListener.availableMode());
    var assistant =
        assistant(null, new ScriptedModel().then(new Answer("Noted.")).then(new Answer("Ok.")));

    assistant.chat(ID, "I moved to Lisbon.");
    assistant.chat(ID, "I prefer window seats.");

    assertThat(warnings).hasSize(1);
  }

  @Test
  void pairingTakesTheStoresSessionsAndScopesAndRefusesOthers() {
    var other = new WorkingMemorySessions(new InMemoryDocumentStore(), engine);

    assertThatThrownBy(
            () -> ConversationCaptureListener.builder().pairedWith(store).sessions(other).build())
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("paired");
    assertThatThrownBy(
            () ->
                ConversationCaptureListener.builder()
                    .conversationScoped("acme", "jordan")
                    .pairedWith(store)
                    .build())
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("paired");
  }
}
