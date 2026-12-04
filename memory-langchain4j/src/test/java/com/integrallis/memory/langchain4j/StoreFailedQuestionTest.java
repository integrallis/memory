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

import com.integrallis.memory.api.extraction.ExtractedMemory;
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.core.WorkingMemorySessions;
import com.integrallis.memory.langchain4j.ConversationCaptureListener.Mode;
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
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * #349: an AI Service whose history lives in LangChain4j's own {@code MessageWindowChatMemory} over
 * this library's {@link MemoryChatMemoryStore} keeps a question whose model call fails marked
 * failed, not as conversation.
 *
 * <p>LangChain4j's chat memory saves the user's message through the store before the model is
 * called and never takes it back. The store is taken from a {@link MemoryChatMemoryProvider}
 * ({@link MemoryChatMemoryProvider#chatMemoryStore()}) and the {@link ConversationCaptureListener}
 * built on that provider is registered on the service, so the question the store saves on the
 * invocation's thread is that invocation's, and its failure marks it. Everything here is
 * LangChain4j's own: {@code AiServices}, {@code MessageWindowChatMemory}, {@code ChatModel}; the
 * model only fails or answers. Run on every line of the CI matrix (1.6.0, 1.17.2, 1.23.0), in each
 * capture mode the line offers.
 */
class StoreFailedQuestionTest {

  private static final MemoryScope SESSION = MemoryScope.of("acme", "jordan").withSession("s1");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");

  /** One millisecond later at every reading, from {@code T0}: turns get distinct, ordered times. */
  private final Clock clock =
      new Clock() {
        private final java.util.concurrent.atomic.AtomicLong millis =
            new java.util.concurrent.atomic.AtomicLong();

        @Override
        public java.time.ZoneId getZone() {
          return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
          return this;
        }

        @Override
        public Instant instant() {
          return T0.plusMillis(millis.incrementAndGet());
        }
      };

  private final MemoryStore engine =
      new MemoryStore(
          new InMemoryDocumentStore(),
          new BruteForceVectorIndex(8),
          new Bm25TextIndex(),
          RetrievalSettings.defaults());
  private final WorkingMemorySessions sessions =
      new WorkingMemorySessions(new InMemoryDocumentStore(), engine);

  @AfterEach
  void tearDown() {
    engine.close();
  }

  interface Assistant {
    String chat(@MemoryId String conversation, @dev.langchain4j.service.UserMessage String text);
  }

  /** A model that answers or fails as scripted, keeping every request it was sent. */
  static final class ScriptedModel implements ChatModel {
    private final Deque<Object> script = new ArrayDeque<>();
    final List<ChatRequest> requests = new ArrayList<>();

    ScriptedModel answer(String text) {
      script.add(text);
      return this;
    }

    ScriptedModel fail(RuntimeException error) {
      script.add(error);
      return this;
    }

    @Override
    public ChatResponse doChat(ChatRequest request) {
      requests.add(request);
      var next = script.remove();
      if (next instanceof RuntimeException error) {
        throw error;
      }
      return ChatResponse.builder().aiMessage(AiMessage.from((String) next)).build();
    }
  }

  static Stream<Mode> modes() {
    return ConversationCaptureListener.availableMode() == Mode.INVOCATION_SUMMARY
        ? Stream.of(Mode.INVOCATION_SUMMARY, Mode.PER_EVENT)
        : Stream.of(Mode.PER_EVENT);
  }

  private final MemoryChatMemoryProvider provider =
      MemoryChatMemoryProvider.builder()
          .sessions(sessions)
          .conversationScoped("acme", "jordan")
          .clock(clock)
          .build();

  /** LangChain4j's window over this library's store, as an application configures it. */
  private Assistant assistant(Mode mode, ScriptedModel model) {
    var capture =
        ConversationCaptureListener.builder().chatMemory(provider).clock(clock).mode(mode).build();
    var store = provider.chatMemoryStore();
    return AiServices.builder(Assistant.class)
        .chatModel(model)
        .chatMemoryProvider(
            id ->
                MessageWindowChatMemory.builder()
                    .id(id)
                    .maxMessages(20)
                    .chatMemoryStore(store)
                    .build())
        .registerListeners(capture.listeners())
        .build();
  }

  private List<MemoryMessage> transcript() {
    return sessions.get(SESSION, clock.instant()).map(s -> s.messages()).orElse(List.of());
  }

  private List<String> offeredToExtraction() {
    var offered = new ArrayList<String>();
    sessions.extractAndStage(
        SESSION,
        (messages, now) -> {
          messages.forEach(m -> offered.add(m.role() + " " + m.content()));
          return List.<ExtractedMemory>of();
        },
        clock.instant());
    return offered;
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

  @ParameterizedTest
  @MethodSource("modes")
  void aQuestionWhoseModelCallFailsIsMarkedFailedThroughTheStore(Mode mode) {
    var model = new ScriptedModel().fail(new IllegalStateException("model unavailable"));
    var assistant = assistant(mode, model);

    assertThatThrownBy(() -> assistant.chat("s1", "Where do I keep the spare key?"))
        .hasMessageContaining("model unavailable");

    assertThat(transcript())
        .filteredOn(m -> m.content().equals("Where do I keep the spare key?"))
        .singleElement()
        .satisfies(turn -> assertThat(turn.isFailed()).as("marked failed").isTrue());
    // Neither the window LangChain4j reads back nor extraction is handed the failed question.
    assertThat(provider.chatMemoryStore().getMessages("s1"))
        .noneMatch(m -> m instanceof UserMessage u && u.singleText().contains("spare key"));
    assertThat(offeredToExtraction()).noneMatch(text -> text.contains("spare key"));
  }

  @ParameterizedTest
  @MethodSource("modes")
  void theNextInvocationDoesNotSendTheFailedQuestionToTheModel(Mode mode) {
    var model =
        new ScriptedModel()
            .fail(new IllegalStateException("model unavailable"))
            .answer("Thursday at ten.");
    var assistant = assistant(mode, model);

    assertThatThrownBy(() -> assistant.chat("s1", "Where do I keep the spare key?"));
    assertThat(assistant.chat("s1", "When is the partner call?")).isEqualTo("Thursday at ten.");

    assertThat(userTexts(model.requests.get(1))).containsExactly("When is the partner call?");
    assertThat(transcript())
        .extracting(m -> m.role() + " " + m.content() + (m.isFailed() ? " [failed]" : ""))
        .containsExactly(
            "USER Where do I keep the spare key? [failed]",
            "USER When is the partner call?",
            "ASSISTANT Thursday at ten.");
  }

  @ParameterizedTest
  @MethodSource("modes")
  void anAnsweredQuestionIsConversation(Mode mode) {
    var model = new ScriptedModel().answer("Under the mat.");
    var assistant = assistant(mode, model);

    assertThat(assistant.chat("s1", "Where do I keep the spare key?")).isEqualTo("Under the mat.");

    assertThat(transcript()).noneMatch(MemoryMessage::isFailed);
    assertThat(offeredToExtraction())
        .containsExactly("USER Where do I keep the spare key?", "ASSISTANT Under the mat.");
  }
}
