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

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.facade.Memory;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.session.DefaultSessionService;
import org.springframework.ai.session.InMemorySessionRepository;
import org.springframework.ai.session.advisor.SessionAdvisors;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import reactor.core.publisher.Flux;

/** Real session/tool chains: defaults must observe the whole invocation, including its failure. */
class SessionToolLoopTest {
  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan").withSession("demo");
  private static final Duration TIMEOUT = Duration.ofSeconds(10);

  enum Outcome {
    CALL_SUCCESS,
    CALL_FAILURE,
    STREAM_SUCCESS,
    STREAM_FAILURE,
    STREAM_CANCEL
  }

  static Stream<Arguments> configurations() {
    return Stream.of(false, true)
        .flatMap(beans -> Stream.of(Outcome.values()).map(outcome -> Arguments.of(beans, outcome)));
  }

  @ParameterizedTest(name = "Boot beans={0}, {1}")
  @MethodSource("configurations")
  void defaultsCaptureAndRecallOnceAcrossTheWholeToolLoop(boolean beans, Outcome outcome) {
    var embeddings = new AtomicInteger();
    Embedder embedder =
        new Embedder() {
          @Override
          public float[] embed(String text) {
            embeddings.incrementAndGet();
            return new float[] {1};
          }

          @Override
          public int dimension() {
            return 1;
          }
        };
    new ApplicationContextRunner()
        .withConfiguration(AutoConfigurations.of(MemoryAutoConfiguration.class))
        .withBean(Embedder.class, () -> embedder)
        .withPropertyValues(
            "integrallis.memory.tenant=acme",
            "integrallis.memory.subject=jordan",
            "integrallis.memory.recall.enabled=true")
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              var memory = context.getBean(Memory.class);
              memory.remember(
                  Principal.user("jordan", "acme"),
                  MemoryRecord.create(
                      "game",
                      SCOPE.segment(),
                      MemoryType.SEMANTIC,
                      "Jordan prefers cooperative board games.",
                      Map.of("authority", "HUMAN"),
                      Instant.now()));
              embeddings.set(0);
              var capture =
                  beans
                      ? context.getBean(ConversationCaptureAdvisor.class)
                      : ConversationCaptureAdvisor.builder()
                          .sessions(memory.sessions())
                          .conversationScoped("acme", "jordan")
                          .build();
              var recall =
                  beans
                      ? context.getBean(MemoryRecallAdvisor.class)
                      : MemoryRecallAdvisor.builder()
                          .store(memory.secured())
                          .actingAs(Principal.user("jordan", "acme"), SCOPE.segment())
                          .embedder(embedder)
                          .build();
              var spring =
                  DefaultSessionService.builder()
                      .sessionRepository(InMemorySessionRepository.builder().build())
                      .build();
              var model = new ToolModel(outcome);
              var game = new GameTool();
              // Deliberately register recall before capture: numeric defaults, not registration
              // order, must put capture around recall and both around the framework's tool loop.
              var client =
                  ChatClient.builder(model)
                      .defaultTools(game)
                      .defaultSystem("You are a board-game assistant.")
                      .defaultAdvisors(SessionAdvisors.builder(spring).build())
                      .defaultAdvisors(recall, capture)
                      .build();
              var request =
                  client.prompt().user("Which game?").advisors(SessionAdvisors.session("demo"));
              switch (outcome) {
                case CALL_SUCCESS ->
                    assertThat(request.call().content()).isEqualTo("Ticket to Ride.");
                case CALL_FAILURE ->
                    assertThatThrownBy(() -> request.call().content()).isSameAs(model.failure);
                case STREAM_SUCCESS ->
                    assertThat(request.stream().content().collectList().block(TIMEOUT))
                        .containsExactly("Ticket to Ride.");
                case STREAM_FAILURE ->
                    assertThatThrownBy(
                            () -> request.stream().content().collectList().block(TIMEOUT))
                        .isSameAs(model.failure);
                case STREAM_CANCEL -> request.stream().content().take(1).blockLast(TIMEOUT);
              }
              assertThat(spring.getActiveMessages("demo"))
                  .noneMatch(
                      message ->
                          message.getText() != null
                              && message
                                  .getText()
                                  .contains("Jordan prefers cooperative board games."));
              assertThat(model.calls.get()).isEqualTo(2);
              assertThat(game.calls.get()).isEqualTo(1);
              assertThat(embeddings.get()).as("recall runs once per user request").isEqualTo(1);
              var transcript = memory.sessions().get(SCOPE, Instant.now()).orElseThrow();
              if (outcome == Outcome.CALL_SUCCESS || outcome == Outcome.STREAM_SUCCESS) {
                assertThat(transcript.messages())
                    .extracting(MemoryMessage::content)
                    .containsExactly("Which game?", "Ticket to Ride.");
                assertThat(transcript.messages()).noneMatch(MemoryMessage::isFailed);
              } else {
                assertThat(transcript.messages())
                    .singleElement()
                    .satisfies(
                        message -> {
                          assertThat(message.content()).isEqualTo("Which game?");
                          assertThat(message.isFailed()).isTrue();
                        });
                assertThat(transcript.contextMessages()).isEmpty();
              }
            });
  }

  static class GameTool {
    final AtomicInteger calls = new AtomicInteger();

    @Tool(description = "Returns the favorite game")
    public String favoriteGame() {
      calls.incrementAndGet();
      return "Ticket to Ride";
    }
  }

  static class ToolModel implements ChatModel {
    final AtomicInteger calls = new AtomicInteger();
    final RuntimeException failure = new IllegalStateException("second model round failed");
    private final Outcome outcome;

    ToolModel(Outcome outcome) {
      this.outcome = outcome;
    }

    @Override
    public ChatOptions getOptions() {
      return ToolCallingChatOptions.builder().build();
    }

    @Override
    public ChatResponse call(Prompt prompt) {
      assertRecalledContext(prompt);
      if (calls.getAndIncrement() == 0) {
        return toolCall();
      }
      if (outcome == Outcome.CALL_FAILURE) {
        throw failure;
      }
      return answer("Ticket to Ride.");
    }

    @Override
    public Flux<ChatResponse> stream(Prompt prompt) {
      return Flux.defer(
          () -> {
            assertRecalledContext(prompt);
            if (calls.getAndIncrement() == 0) {
              return Flux.just(toolCall());
            }
            return switch (outcome) {
              case STREAM_FAILURE ->
                  Flux.just(answer("Partial answer")).concatWith(Flux.error(failure));
              case STREAM_CANCEL -> Flux.just(answer("Partial answer")).concatWith(Flux.never());
              default -> Flux.just(answer("Ticket to Ride."));
            };
          });
    }

    private static void assertRecalledContext(Prompt prompt) {
      assertThat(prompt.getSystemMessage().getText())
          .startsWith("You are a board-game assistant.")
          .contains("Jordan prefers cooperative board games.");
    }

    private static ChatResponse toolCall() {
      return new ChatResponse(
          List.of(
              new Generation(
                  AssistantMessage.builder()
                      .content("")
                      .toolCalls(
                          List.of(
                              new AssistantMessage.ToolCall(
                                  "call-1", "function", "favoriteGame", "{}")))
                      .build())));
    }

    private static ChatResponse answer(String text) {
      return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
    }
  }
}
