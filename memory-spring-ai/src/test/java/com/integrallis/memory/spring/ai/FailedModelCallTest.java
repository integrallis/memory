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
package com.integrallis.memory.spring.ai;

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
import com.integrallis.memory.security.SecuredMemoryStore;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.api.Advisor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;

/**
 * #296: a model call that fails must not leave the user's turn in working memory as a question
 * nobody answered, because the next turn then recalls it as context.
 *
 * <p>Every test drives a real {@link ChatClient} over a model that fails, so the advisor runs
 * inside Spring AI's own chain exactly as an application's does, and every test observes working
 * memory itself: the transcript, what extraction is offered next, and what the next turn's recall
 * puts in front of the model. The default policy is the one under test here; {@code
 * FailedTurnPolicyTest} pins both policies side by side.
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

  /** What the model does next: answer, fail, or stream some tokens and then maybe fail. */
  sealed interface Step permits Answer, Failure, Stream {}

  record Answer(String text) implements Step {}

  record Failure(RuntimeException error) implements Step {}

  record Stream(List<String> tokens, RuntimeException error) implements Step {}

  /** A model that follows a script and keeps every prompt it was sent. */
  static final class ScriptedModel implements ChatModel {
    private final Deque<Step> script = new ArrayDeque<>();
    final List<Prompt> prompts = new ArrayList<>();

    ScriptedModel then(Step step) {
      script.add(step);
      return this;
    }

    @Override
    public ChatResponse call(Prompt prompt) {
      prompts.add(prompt);
      return switch (script.remove()) {
        case Answer answer -> response(answer.text());
        case Failure failure -> throw failure.error();
        case Stream stream -> throw new AssertionError("a call was scripted to stream");
      };
    }

    @Override
    public Flux<ChatResponse> stream(Prompt prompt) {
      prompts.add(prompt);
      return switch (script.remove()) {
        case Answer answer -> Flux.just(response(answer.text()));
        case Failure failure -> Flux.error(failure.error());
        case Stream stream -> {
          var tokens = Flux.fromIterable(stream.tokens()).map(ScriptedModel::response);
          yield stream.error() == null ? tokens : tokens.concatWith(Flux.error(stream.error()));
        }
      };
    }

    private static ChatResponse response(String text) {
      return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
    }
  }

  private ConversationCaptureAdvisor capture() {
    return ConversationCaptureAdvisor.builder()
        .sessions(sessions)
        .session(SESSION)
        .clock(CLOCK)
        .build();
  }

  private MemoryRecallAdvisor recall() {
    return MemoryRecallAdvisor.builder()
        .store(secured)
        .actingAs(SELF, JORDAN)
        .embedder(EMBEDDER)
        .clock(CLOCK)
        .build();
  }

  private static ChatClient client(ChatModel model, Advisor... advisors) {
    return ChatClient.builder(model).defaultAdvisors(advisors).build();
  }

  private List<MemoryMessage> transcript() {
    return sessions.get(SESSION, T0).map(s -> s.messages()).orElse(List.of());
  }

  /** What the next extraction is offered, read by running one and recording its input. */
  private List<String> offeredToExtraction() {
    var offered = new ArrayList<String>();
    sessions.extractAndStage(
        SESSION,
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
  private void extractAndPromote() {
    offeredToExtraction();
    sessions.promote(
        SESSION, EMBEDDER, AdmissionSettings.defaults(), MemoryGovernor.none(), T0, true);
  }

  /** Every system and user text of the prompt the model received, in order. */
  private static String sentText(Prompt prompt) {
    var text = new StringBuilder();
    prompt.getInstructions().forEach(m -> text.append(m.getText()).append('\n'));
    return text.toString();
  }

  // --- Call ------------------------------------------------------------------

  @Test
  void aFailedCallRethrowsTheModelsExceptionAndLeavesNoUnansweredTurn() {
    var down = new IllegalStateException("model down");
    var chat = client(new ScriptedModel().then(new Failure(down)), capture());

    assertThatThrownBy(() -> chat.prompt().user("I moved to Lisbon.").call().content())
        .isSameAs(down);

    assertThat(transcript()).isEmpty();
  }

  @Test
  void afterAFailedCallTheNextTurnLandsAloneAndExtractionIsOfferedOnlyAnsweredTurns() {
    var chat =
        client(
            new ScriptedModel()
                .then(new Failure(new IllegalStateException("model down")))
                .then(new Answer("Noted.")),
            capture());

    assertThatThrownBy(() -> chat.prompt().user("I moved to Lisbon.").call().content())
        .hasMessage("model down");
    chat.prompt().user("I prefer window seats.").call().content();

    assertThat(transcript())
        .extracting(m -> m.role() + " " + m.content())
        .containsExactly("USER I prefer window seats.", "ASSISTANT Noted.");
    assertThat(offeredToExtraction())
        .containsExactly("USER I prefer window seats.", "ASSISTANT Noted.");
  }

  /**
   * The end-to-end shape of the defect: a curation pass between turns promotes what working memory
   * holds, and the next turn's recall puts it in front of the model. A failed turn must not reach
   * the model that way.
   */
  @Test
  void theNextTurnsRecallDoesNotPresentTheUnansweredQuestionAsContext() {
    var model =
        new ScriptedModel()
            .then(new Failure(new IllegalStateException("model down")))
            .then(new Answer("I do not know."));
    var chat = client(model, capture(), recall());

    assertThatThrownBy(() -> chat.prompt().user("I moved to Lisbon.").call().content())
        .hasMessage("model down");
    extractAndPromote();
    chat.prompt().user("Did I move to Lisbon?").call().content();

    assertThat(sentText(model.prompts.get(1))).doesNotContain("I moved to Lisbon.");
  }

  // --- Stream ----------------------------------------------------------------

  @Test
  void aStreamThatFailsBeforeAnyTokenRethrowsAndLeavesNoUnansweredTurn() {
    var down = new IllegalStateException("model down");
    var chat = client(new ScriptedModel().then(new Failure(down)), capture());

    assertThatThrownBy(
            () -> chat.prompt().user("I moved to Lisbon.").stream().content().collectList().block())
        .isSameAs(down);

    assertThat(transcript()).isEmpty();
  }

  /**
   * A stream that fails after some tokens stores neither the question nor the half answer: the
   * partial text is not an answer, and Spring AI's own aggregation drops it too.
   */
  @Test
  void aStreamThatFailsMidAnswerStoresNeitherTheQuestionNorThePartialAnswer() {
    var cut = new IllegalStateException("connection reset");
    var chat =
        client(
            new ScriptedModel().then(new Stream(List.of("You moved ", "to Lis"), cut)), capture());

    assertThatThrownBy(
            () -> chat.prompt().user("I moved to Lisbon.").stream().content().collectList().block())
        .isSameAs(cut);

    assertThat(transcript()).isEmpty();
    assertThat(offeredToExtraction()).isEmpty();
  }

  @Test
  void aStreamThatCompletesIsStillCapturedAsOneAnswer() {
    var chat = client(new ScriptedModel().then(new Stream(List.of("Noted", "."), null)), capture());

    chat.prompt().user("I moved to Lisbon.").stream().content().collectList().block();

    assertThat(transcript())
        .extracting(m -> m.role() + " " + m.content())
        .containsExactly("USER I moved to Lisbon.", "ASSISTANT Noted.");
  }

  @Test
  void afterAFailedStreamTheNextTurnsRecallDoesNotPresentTheUnansweredQuestion() {
    var model =
        new ScriptedModel()
            .then(new Stream(List.of("You moved"), new IllegalStateException("connection reset")))
            .then(new Answer("I do not know."));
    var chat = client(model, capture(), recall());

    assertThatThrownBy(
            () -> chat.prompt().user("I moved to Lisbon.").stream().content().collectList().block())
        .hasMessage("connection reset");
    extractAndPromote();
    chat.prompt().user("Did I move to Lisbon?").call().content();

    assertThat(sentText(model.prompts.get(1))).doesNotContain("I moved to Lisbon.");
  }
}
