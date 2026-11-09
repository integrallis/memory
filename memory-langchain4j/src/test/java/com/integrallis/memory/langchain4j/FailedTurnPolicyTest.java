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
import com.integrallis.memory.core.FailedTurnPolicy;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.core.WorkingMemorySessions;
import com.integrallis.memory.langchain4j.ConversationCaptureListener.Mode;
import com.integrallis.memory.langchain4j.FailedModelCallTest.Answer;
import com.integrallis.memory.langchain4j.FailedModelCallTest.Failure;
import com.integrallis.memory.langchain4j.FailedModelCallTest.Partial;
import com.integrallis.memory.langchain4j.FailedModelCallTest.ScriptedModel;
import com.integrallis.memory.langchain4j.FailedModelCallTest.Stateless;
import com.integrallis.memory.langchain4j.FailedModelCallTest.StreamingAssistant;
import com.integrallis.memory.security.SecuredMemoryStore;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.service.AiServices;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * #296: both failed-turn policies, side by side, through a real {@code AiServices} proxy in every
 * capture mode the classpath offers. The owner chooses one before merge; each test states what the
 * transcript holds under each, and what both share: extraction is never offered the failed
 * question, the next turn's recall never presents it, and the history window this library serves as
 * a {@code ChatMemoryStore} never hands it back to the model.
 */
class FailedTurnPolicyTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final MemoryScope DEFAULT_SESSION =
      JORDAN.withSession(ConversationCaptureListener.DEFAULT_CONVERSATION_ID);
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

  static Stream<Arguments> cases() {
    var modes =
        ConversationCaptureListener.availableMode() == Mode.INVOCATION_SUMMARY
            ? List.of(Mode.INVOCATION_SUMMARY, Mode.PER_EVENT)
            : List.of(Mode.PER_EVENT);
    return modes.stream()
        .flatMap(
            mode -> Stream.of(FailedTurnPolicy.values()).map(policy -> Arguments.of(mode, policy)));
  }

  private ConversationCaptureListener capture(Mode mode, FailedTurnPolicy policy) {
    return ConversationCaptureListener.builder()
        .sessions(sessions)
        .conversationScoped("acme", "jordan")
        .clock(CLOCK)
        .executor(Runnable::run)
        .mode(mode)
        .failedTurns(policy)
        .build();
  }

  private List<String> transcript(MemoryScope session) {
    return sessions
        .get(session, T0)
        .map(s -> s.messages().stream().map(FailedTurnPolicyTest::line).toList())
        .orElse(List.of());
  }

  private static String line(MemoryMessage m) {
    return m.role() + (m.isFailed() ? " [failed] " : " ") + m.content();
  }

  private List<String> extractAndPromote(MemoryScope session) {
    var offered = new ArrayList<String>();
    sessions.extractAndStage(
        session,
        (messages, now) -> {
          messages.forEach(m -> offered.add(line(m)));
          return messages.stream()
              .filter(m -> m.role() == MemoryMessage.Role.USER)
              .map(m -> ExtractedMemory.semantic(m.content()))
              .toList();
        },
        T0);
    sessions.promote(
        session, EMBEDDER, AdmissionSettings.defaults(), MemoryGovernor.none(), T0, true);
    return offered;
  }

  /** What a {@link MemoryChatMemoryStore} over this session hands LangChain4j as history. */
  private List<String> historyWindow(String memoryId) {
    var store =
        new MemoryChatMemoryStore(
            sessions, MemoryChatMemoryStore.defaultScopes("acme", "jordan"), CLOCK);
    return store.getMessages(memoryId).stream().map(FailedTurnPolicyTest::text).toList();
  }

  private static String text(ChatMessage message) {
    return message instanceof UserMessage user
        ? "USER " + user.singleText()
        : "ASSISTANT " + ((dev.langchain4j.data.message.AiMessage) message).text();
  }

  @ParameterizedTest
  @MethodSource("cases")
  void aFailedCallThenAnAnsweredOne(Mode mode, FailedTurnPolicy policy) {
    var down = new IllegalStateException("model down");
    var model = new ScriptedModel().then(new Failure(down)).then(new Answer("I do not know."));
    var assistant =
        AiServices.builder(Stateless.class)
            .chatModel(model.blocking())
            .contentRetriever(
                MemoryContentRetriever.builder()
                    .store(secured)
                    .actingAs(SELF, JORDAN)
                    .embedder(EMBEDDER)
                    .build())
            .registerListeners(capture(mode, policy).listeners())
            .build();

    assertThatThrownBy(() -> assistant.chat("I moved to Lisbon.")).isSameAs(down);
    var offered = extractAndPromote(DEFAULT_SESSION);
    assistant.chat("Did I move to Lisbon?");

    if (policy == FailedTurnPolicy.ROLL_BACK) {
      assertThat(transcript(DEFAULT_SESSION))
          .containsExactly("USER Did I move to Lisbon?", "ASSISTANT I do not know.");
    } else {
      assertThat(transcript(DEFAULT_SESSION))
          .containsExactly(
              "USER [failed] I moved to Lisbon.",
              "USER Did I move to Lisbon?",
              "ASSISTANT I do not know.");
    }
    assertThat(offered).isEmpty();
    assertThat(historyWindow(ConversationCaptureListener.DEFAULT_CONVERSATION_ID))
        .containsExactly("USER Did I move to Lisbon?", "ASSISTANT I do not know.");
    var sent = model.requests.get(1).messages().getLast();
    assertThat(((UserMessage) sent).singleText()).doesNotContain("I moved to Lisbon.");
  }

  @ParameterizedTest
  @MethodSource("cases")
  void aStreamThatFailsMidAnswer(Mode mode, FailedTurnPolicy policy) {
    var cut = new IllegalStateException("connection reset");
    var model = new ScriptedModel().then(new Partial(List.of("You moved ", "to Lis"), cut));
    var assistant =
        AiServices.builder(StreamingAssistant.class)
            .streamingChatModel(model.streaming())
            .chatMemoryProvider(id -> MessageWindowChatMemory.withMaxMessages(20))
            .registerListeners(capture(mode, policy).listeners())
            .build();

    var done = new CompletableFuture<String>();
    assistant
        .chat("acme/jordan/s1", "I moved to Lisbon.")
        .onPartialResponse(token -> {})
        .onCompleteResponse(response -> done.complete(response.aiMessage().text()))
        .onError(done::completeExceptionally)
        .start();
    assertThatThrownBy(() -> done.get(10, TimeUnit.SECONDS))
        .isInstanceOf(ExecutionException.class)
        .cause()
        .isSameAs(cut);

    // The partial answer is stored under neither policy.
    if (policy == FailedTurnPolicy.ROLL_BACK) {
      assertThat(transcript(SESSION)).isEmpty();
    } else {
      assertThat(transcript(SESSION)).containsExactly("USER [failed] I moved to Lisbon.");
    }
    assertThat(historyWindow("acme/jordan/s1")).isEmpty();
    assertThat(extractAndPromote(SESSION)).isEmpty();
  }
}
