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
import com.integrallis.memory.api.extraction.WorkingMemoryListener;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryRecord;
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
import java.util.concurrent.CopyOnWriteArrayList;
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
 * #296: a model call that fails leaves the user's turn in working memory marked failed, never as a
 * question nobody answered that the next turn recalls as context.
 *
 * <p>Every test drives a real {@link ChatClient} over a model that fails, so the advisor runs
 * inside Spring AI's own chain exactly as an application's does, and every test observes working
 * memory itself: the transcript (where the failed turn shows, marked), what extraction is offered
 * next, what was staged, and what the next turn's recall puts in front of the model.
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
  private final List<String> discarded = new CopyOnWriteArrayList<>();
  private final WorkingMemorySessions sessions =
      new WorkingMemorySessions(
          new InMemoryDocumentStore(),
          engine,
          new WorkingMemoryListener() {
            @Override
            public void stagedDiscarded(
                MemoryScope session,
                WorkingMemoryListener.Discard reason,
                List<MemoryRecord> gone) {
              gone.forEach(record -> discarded.add(reason + " " + record.content()));
            }
          });

  @AfterEach
  void tearDown() {
    engine.close();
  }

  // --- Fixtures -------------------------------------------------------------

  /** What the model does next: answer, fail, stream some tokens and maybe fail, or act first. */
  sealed interface Step permits Answer, Failure, Stream, During {}

  record Answer(String text) implements Step {}

  record Failure(RuntimeException error) implements Step {}

  record Stream(List<String> tokens, RuntimeException error) implements Step {}

  /** Runs {@code meanwhile} while the model is working, then does {@code then}. */
  record During(Runnable meanwhile, Step then) implements Step {}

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
      return call(script.remove());
    }

    private static ChatResponse call(Step step) {
      return switch (step) {
        case Answer answer -> response(answer.text());
        case Failure failure -> throw failure.error();
        case Stream stream -> throw new AssertionError("a call was scripted to stream");
        case During during -> {
          during.meanwhile().run();
          yield call(during.then());
        }
      };
    }

    @Override
    public Flux<ChatResponse> stream(Prompt prompt) {
      prompts.add(prompt);
      return stream(script.remove());
    }

    private static Flux<ChatResponse> stream(Step step) {
      return switch (step) {
        case Answer answer -> Flux.just(response(answer.text()));
        case Failure failure -> Flux.error(failure.error());
        case Stream stream -> {
          var tokens = Flux.fromIterable(stream.tokens()).map(ScriptedModel::response);
          yield stream.error() == null ? tokens : tokens.concatWith(Flux.error(stream.error()));
        }
        case During during ->
            Flux.defer(
                () -> {
                  during.meanwhile().run();
                  return stream(during.then());
                });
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

  /** The transcript as a reader of the session sees it, a failed turn marked as one. */
  private List<String> transcript() {
    return sessions
        .get(SESSION, T0)
        .map(s -> s.messages().stream().map(FailedModelCallTest::line).toList())
        .orElse(List.of());
  }

  private List<String> context() {
    return sessions
        .get(SESSION, T0)
        .map(s -> s.contextMessages().stream().map(FailedModelCallTest::line).toList())
        .orElse(List.of());
  }

  private List<String> staged() {
    return sessions
        .get(SESSION, T0)
        .map(s -> s.staged().stream().map(MemoryRecord::content).toList())
        .orElse(List.of());
  }

  private static String line(MemoryMessage m) {
    return m.role() + (m.isFailed() ? " [failed] " : " ") + m.content();
  }

  /** Runs one extraction pass; answers with what it was offered. Every user turn is a memory. */
  private List<String> extract() {
    var offered = new ArrayList<String>();
    sessions.extractAndStage(
        SESSION,
        (messages, now) -> {
          messages.forEach(m -> offered.add(line(m)));
          return messages.stream()
              .filter(m -> m.role() == MemoryMessage.Role.USER)
              .map(m -> ExtractedMemory.semantic(m.content()))
              .toList();
        },
        T0);
    return offered;
  }

  /** Extracts what working memory offers and promotes it, as a curation pass between turns does. */
  private List<String> extractAndPromote() {
    var offered = extract();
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
    return offered;
  }

  /** Every system and user text of the prompt the model received, in order. */
  private static String sentText(Prompt prompt) {
    var text = new StringBuilder();
    prompt.getInstructions().forEach(m -> text.append(m.getText()).append('\n'));
    return text.toString();
  }

  // --- Call ------------------------------------------------------------------

  @Test
  void aFailedCallRethrowsTheModelsExceptionAndKeepsTheTurnMarkedFailed() {
    var down = new IllegalStateException("model down");
    var chat = client(new ScriptedModel().then(new Failure(down)), capture());

    assertThatThrownBy(() -> chat.prompt().user("I moved to Lisbon.").call().content())
        .isSameAs(down);

    assertThat(transcript()).containsExactly("USER [failed] I moved to Lisbon.");
    assertThat(context()).isEmpty();
  }

  /**
   * The end-to-end shape of the defect: a curation pass between turns promotes what working memory
   * holds, and the next turn's recall puts it in front of the model. A failed turn must not reach
   * the model that way, nor be offered to extraction.
   */
  @Test
  void afterAFailedCallTheNextTurnsRecallDoesNotPresentTheUnansweredQuestion() {
    var model =
        new ScriptedModel()
            .then(new Failure(new IllegalStateException("model down")))
            .then(new Answer("I do not know."));
    var chat = client(model, capture(), recall());

    assertThatThrownBy(() -> chat.prompt().user("I moved to Lisbon.").call().content())
        .hasMessage("model down");
    assertThat(extractAndPromote()).isEmpty();
    chat.prompt().user("Did I move to Lisbon?").call().content();

    assertThat(sentText(model.prompts.get(1))).doesNotContain("I moved to Lisbon.");
    assertThat(transcript())
        .containsExactly(
            "USER [failed] I moved to Lisbon.",
            "USER Did I move to Lisbon?",
            "ASSISTANT I do not know.");
    assertThat(context()).containsExactly("USER Did I move to Lisbon?", "ASSISTANT I do not know.");
    assertThat(extract()).containsExactly("USER Did I move to Lisbon?", "ASSISTANT I do not know.");
  }

  /**
   * An extraction pass that runs while the model is still working is offered the in-flight turn.
   * When the call then fails, nothing that pass staged survives: the memory is dropped through the
   * #294 discard step as {@code FAILED_TURN}, and the answered turns the same pass consumed are
   * offered again, without the failed one.
   */
  @Test
  void whatAnExtractionDuringTheCallStagedFromTheFailedTurnIsDiscarded() {
    var chat =
        client(
            new ScriptedModel()
                .then(new Answer("Noted."))
                .then(
                    new During(
                        this::extract, new Failure(new IllegalStateException("model down")))),
            capture());
    chat.prompt().user("I prefer window seats.").call().content();

    assertThatThrownBy(() -> chat.prompt().user("I moved to Lisbon.").call().content())
        .hasMessage("model down");

    assertThat(staged()).isEmpty();
    assertThat(discarded)
        .containsExactlyInAnyOrder(
            "FAILED_TURN I prefer window seats.", "FAILED_TURN I moved to Lisbon.");
    assertThat(sessions.discards().stagedFailedTurn()).isEqualTo(2);
    assertThat(extract()).containsExactly("USER I prefer window seats.", "ASSISTANT Noted.");
    assertThat(staged()).containsExactly("I prefer window seats.");
  }

  // --- Stream ----------------------------------------------------------------

  @Test
  void aStreamThatFailsBeforeAnyTokenRethrowsAndKeepsTheTurnMarkedFailed() {
    var down = new IllegalStateException("model down");
    var chat = client(new ScriptedModel().then(new Failure(down)), capture());

    assertThatThrownBy(
            () -> chat.prompt().user("I moved to Lisbon.").stream().content().collectList().block())
        .isSameAs(down);

    assertThat(transcript()).containsExactly("USER [failed] I moved to Lisbon.");
  }

  /**
   * A stream that fails after some tokens stores none of the half answer: the partial text is not
   * an answer, and Spring AI's own aggregation drops it too.
   */
  @Test
  void aStreamThatFailsMidAnswerStoresNoneOfThePartialAnswer() {
    var cut = new IllegalStateException("connection reset");
    var model = new ScriptedModel().then(new Stream(List.of("You moved ", "to Lis"), cut));
    var chat = client(model, capture(), recall());

    assertThatThrownBy(
            () -> chat.prompt().user("I moved to Lisbon.").stream().content().collectList().block())
        .isSameAs(cut);

    assertThat(transcript()).containsExactly("USER [failed] I moved to Lisbon.");
    assertThat(extract()).isEmpty();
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

  @Test
  void whatAnExtractionDuringAStreamStagedFromTheFailedTurnIsDiscarded() {
    var chat =
        client(
            new ScriptedModel()
                .then(
                    new During(
                        this::extract,
                        new Stream(List.of("You"), new IllegalStateException("connection reset")))),
            capture());

    assertThatThrownBy(
            () -> chat.prompt().user("I moved to Lisbon.").stream().content().collectList().block())
        .hasMessage("connection reset");

    assertThat(staged()).isEmpty();
    assertThat(discarded).containsExactly("FAILED_TURN I moved to Lisbon.");
  }

  /** A stream the caller abandons before it completes is settled like a failure. */
  @Test
  void aStreamCancelledBeforeItCompletesKeepsTheTurnMarkedFailed() {
    var model = new ScriptedModel().then(new Stream(List.of("You moved ", "to Lisbon."), null));
    var chat = client(model, capture());

    chat.prompt().user("I moved to Lisbon.").stream().content().take(1).blockLast();

    assertThat(transcript()).containsExactly("USER [failed] I moved to Lisbon.");
  }

  @Test
  void aStreamThatCompletesIsStillCapturedAsOneAnswer() {
    var chat = client(new ScriptedModel().then(new Stream(List.of("Noted", "."), null)), capture());

    chat.prompt().user("I moved to Lisbon.").stream().content().collectList().block();

    assertThat(transcript()).containsExactly("USER I moved to Lisbon.", "ASSISTANT Noted.");
  }
}
