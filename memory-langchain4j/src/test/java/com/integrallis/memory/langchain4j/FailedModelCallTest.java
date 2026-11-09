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
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.core.WorkingMemorySessions;
import com.integrallis.memory.langchain4j.ConversationCaptureListener.Mode;
import com.integrallis.memory.security.SecuredMemoryStore;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.TokenStream;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * #296: an AI Service invocation that fails must not leave the user's turn in working memory as a
 * question nobody answered, because the next turn then recalls it as context.
 *
 * <p>Every test drives a real {@code AiServices} proxy over a model that fails, in every capture
 * mode the classpath offers, and observes working memory itself: the transcript, what extraction is
 * offered next, and what the next turn's recall puts in front of the model. The default policy is
 * the one under test here; {@code FailedTurnPolicyTest} pins both policies side by side.
 */
class FailedModelCallTest {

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
  private final WorkingMemorySessions sessions =
      new WorkingMemorySessions(new InMemoryDocumentStore(), engine);

  @AfterEach
  void tearDown() {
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

  /** No conversation id and no chat memory: only recall can carry an earlier turn forward. */
  interface Stateless {
    String chat(String text);
  }

  /** What the model does next: answer, fail, or stream some tokens and then maybe fail. */
  sealed interface Step permits Answer, Failure, Partial {}

  record Answer(String text) implements Step {}

  record Failure(RuntimeException error) implements Step {}

  record Partial(List<String> tokens, RuntimeException error) implements Step {}

  /** A scripted model that keeps every request it was sent, reachable as either model type. */
  static final class ScriptedModel {
    private final Deque<Step> script = new ArrayDeque<>();
    final List<ChatRequest> requests = new ArrayList<>();

    ScriptedModel then(Step step) {
      script.add(step);
      return this;
    }

    ChatModel blocking() {
      return new ChatModel() {
        @Override
        public ChatResponse doChat(ChatRequest request) {
          requests.add(request);
          return switch (script.remove()) {
            case Answer answer -> response(answer.text());
            case Failure failure -> throw failure.error();
            case Partial partial -> throw new AssertionError("a call was scripted to stream");
          };
        }
      };
    }

    StreamingChatModel streaming() {
      return new StreamingChatModel() {
        @Override
        public void doChat(ChatRequest request, StreamingChatResponseHandler handler) {
          requests.add(request);
          switch (script.remove()) {
            case Answer answer -> {
              handler.onPartialResponse(answer.text());
              handler.onCompleteResponse(response(answer.text()));
            }
            case Failure failure -> handler.onError(failure.error());
            case Partial partial -> {
              partial.tokens().forEach(handler::onPartialResponse);
              if (partial.error() == null) {
                handler.onCompleteResponse(response(String.join("", partial.tokens())));
              } else {
                handler.onError(partial.error());
              }
            }
          }
        }
      };
    }

    private static ChatResponse response(String text) {
      return ChatResponse.builder().aiMessage(AiMessage.from(text)).build();
    }
  }

  static Stream<Mode> modes() {
    return ConversationCaptureListener.availableMode() == Mode.INVOCATION_SUMMARY
        ? Stream.of(Mode.INVOCATION_SUMMARY, Mode.PER_EVENT)
        : Stream.of(Mode.PER_EVENT);
  }

  private ConversationCaptureListener capture(Mode mode) {
    return ConversationCaptureListener.builder()
        .sessions(sessions)
        .conversationScoped("acme", "jordan")
        .clock(CLOCK)
        .executor(Runnable::run)
        .mode(mode)
        .build();
  }

  private static Assistant assistant(ConversationCaptureListener capture, ScriptedModel model) {
    return AiServices.builder(Assistant.class)
        .chatModel(model.blocking())
        .chatMemoryProvider(id -> MessageWindowChatMemory.withMaxMessages(20))
        .registerListeners(capture.listeners())
        .build();
  }

  private static StreamingAssistant streaming(
      ConversationCaptureListener capture, ScriptedModel model) {
    return AiServices.builder(StreamingAssistant.class)
        .streamingChatModel(model.streaming())
        .chatMemoryProvider(id -> MessageWindowChatMemory.withMaxMessages(20))
        .registerListeners(capture.listeners())
        .build();
  }

  /** Streams to the end and answers with the full text, or throws what the stream failed with. */
  private static String drain(TokenStream stream) throws Throwable {
    var done = new CompletableFuture<String>();
    var seen = new StringBuilder();
    stream
        .onPartialResponse(seen::append)
        .onCompleteResponse(response -> done.complete(response.aiMessage().text()))
        .onError(done::completeExceptionally)
        .start();
    try {
      return done.get(10, TimeUnit.SECONDS);
    } catch (ExecutionException failed) {
      throw failed.getCause();
    }
  }

  private List<MemoryMessage> transcript(MemoryScope session) {
    return sessions.get(session, T0).map(s -> s.messages()).orElse(List.of());
  }

  /** What the next extraction is offered, read by running one and recording its input. */
  private List<String> offeredToExtraction(MemoryScope session) {
    var offered = new ArrayList<String>();
    sessions.extractAndStage(
        session,
        (messages, now) -> {
          messages.forEach(m -> offered.add(m.role() + " " + m.content()));
          return messages.stream()
              .filter(m -> m.role() == MemoryMessage.Role.USER)
              .map(m -> ExtractedMemory.semantic(m.content()))
              .toList();
        },
        T0);
    return offered;
  }

  /** Extracts what working memory offers and promotes it, as a curation pass between turns does. */
  private void extractAndPromote(MemoryScope session) {
    offeredToExtraction(session);
    sessions.promote(
        session, EMBEDDER, AdmissionSettings.defaults(), MemoryGovernor.none(), T0, true);
  }

  private static String sentText(ChatRequest request) {
    var text = new StringBuilder();
    for (ChatMessage message : request.messages()) {
      if (message instanceof UserMessage user) {
        text.append(user.singleText()).append('\n');
      } else if (message instanceof SystemMessage system) {
        text.append(system.text()).append('\n');
      }
    }
    return text.toString();
  }

  // --- Call ------------------------------------------------------------------

  @ParameterizedTest
  @MethodSource("modes")
  void aFailedCallLeavesNoUnansweredTurn(Mode mode) {
    var down = new IllegalStateException("model down");
    var assistant = assistant(capture(mode), new ScriptedModel().then(new Failure(down)));

    assertThatThrownBy(() -> assistant.chat("acme/jordan/s1", "I moved to Lisbon.")).isSameAs(down);

    assertThat(transcript(SESSION)).isEmpty();
  }

  @ParameterizedTest
  @MethodSource("modes")
  void afterAFailedCallTheNextTurnLandsAloneAndExtractionIsOfferedOnlyAnsweredTurns(Mode mode) {
    var assistant =
        assistant(
            capture(mode),
            new ScriptedModel()
                .then(new Failure(new IllegalStateException("model down")))
                .then(new Answer("Noted.")));

    assertThatThrownBy(() -> assistant.chat("acme/jordan/s1", "I moved to Lisbon."))
        .hasMessage("model down");
    assistant.chat("acme/jordan/s1", "I prefer window seats.");

    assertThat(transcript(SESSION))
        .extracting(m -> m.role() + " " + m.content())
        .containsExactly("USER I prefer window seats.", "ASSISTANT Noted.");
    assertThat(offeredToExtraction(SESSION))
        .containsExactly("USER I prefer window seats.", "ASSISTANT Noted.");
  }

  /**
   * The end-to-end shape of the defect: a curation pass between turns promotes what working memory
   * holds, and the next turn's retrieval puts it in front of the model. The service keeps no chat
   * memory, so recall is the only way the failed turn could reach the second request.
   */
  @ParameterizedTest
  @MethodSource("modes")
  void theNextTurnsRecallDoesNotPresentTheUnansweredQuestionAsContext(Mode mode) {
    var model =
        new ScriptedModel()
            .then(new Failure(new IllegalStateException("model down")))
            .then(new Answer("I do not know."));
    var assistant =
        AiServices.builder(Stateless.class)
            .chatModel(model.blocking())
            .contentRetriever(
                MemoryContentRetriever.builder()
                    .store(secured)
                    .actingAs(SELF, JORDAN)
                    .embedder(EMBEDDER)
                    .build())
            .registerListeners(capture(mode).listeners())
            .build();
    var session = JORDAN.withSession(ConversationCaptureListener.DEFAULT_CONVERSATION_ID);

    assertThatThrownBy(() -> assistant.chat("I moved to Lisbon.")).hasMessage("model down");
    extractAndPromote(session);
    assistant.chat("Did I move to Lisbon?");

    assertThat(sentText(model.requests.get(1))).doesNotContain("I moved to Lisbon.");
  }

  // --- Stream ----------------------------------------------------------------

  @ParameterizedTest
  @MethodSource("modes")
  void aStreamThatFailsBeforeAnyTokenLeavesNoUnansweredTurn(Mode mode) {
    var down = new IllegalStateException("model down");
    var assistant = streaming(capture(mode), new ScriptedModel().then(new Failure(down)));

    assertThatThrownBy(() -> drain(assistant.chat("acme/jordan/s1", "I moved to Lisbon.")))
        .isSameAs(down);

    assertThat(transcript(SESSION)).isEmpty();
  }

  /**
   * A stream that fails after some tokens stores neither the question nor the half answer: the
   * partial text is not an answer, and LangChain4j's own chat memory does not keep it either.
   */
  @ParameterizedTest
  @MethodSource("modes")
  void aStreamThatFailsMidAnswerStoresNeitherTheQuestionNorThePartialAnswer(Mode mode) {
    var cut = new IllegalStateException("connection reset");
    var assistant =
        streaming(
            capture(mode),
            new ScriptedModel().then(new Partial(List.of("You moved ", "to Lis"), cut)));

    assertThatThrownBy(() -> drain(assistant.chat("acme/jordan/s1", "I moved to Lisbon.")))
        .isSameAs(cut);

    assertThat(transcript(SESSION)).isEmpty();
    assertThat(offeredToExtraction(SESSION)).isEmpty();
  }

  @ParameterizedTest
  @MethodSource("modes")
  void aStreamThatCompletesIsStillCapturedAsOneAnswer(Mode mode) throws Throwable {
    var assistant =
        streaming(
            capture(mode), new ScriptedModel().then(new Partial(List.of("Noted", "."), null)));

    assertThat(drain(assistant.chat("acme/jordan/s1", "I moved to Lisbon."))).isEqualTo("Noted.");

    assertThat(transcript(SESSION))
        .extracting(m -> m.role() + " " + m.content())
        .containsExactly("USER I moved to Lisbon.", "ASSISTANT Noted.");
  }
}
