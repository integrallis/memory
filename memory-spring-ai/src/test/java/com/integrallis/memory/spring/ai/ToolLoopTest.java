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
import com.integrallis.memory.spring.ai.ToolLoopFixtures.GameTool;
import com.integrallis.memory.spring.ai.ToolLoopFixtures.Outcome;
import com.integrallis.memory.spring.ai.ToolLoopFixtures.ToolModel;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/**
 * The library's capture and recall advisors around the framework's own tool loop, on every
 * supported Spring AI line (1.1, 2.0, 2.1): the build job runs it on the 2.0 baseline and each
 * framework-compat cell on its line. Defaults must observe the whole invocation, including its
 * failure: recall once per user request and in every model round, capture once, a failed round
 * marked failed. {@code SessionToolLoopTest} drives the same loop through the 2.1-only session
 * recipe ({@code SessionAdvisors}, compiled only on 2.1) and adds the check that recalled memory
 * stays out of the session's history.
 */
class ToolLoopTest {
  static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan").withSession("demo");
  static final Duration TIMEOUT = Duration.ofSeconds(10);

  static Stream<Arguments> configurations() {
    return Stream.of(false, true)
        .flatMap(beans -> Stream.of(Outcome.values()).map(outcome -> Arguments.of(beans, outcome)));
  }

  @ParameterizedTest(name = "Boot beans={0}, {1}")
  @MethodSource("configurations")
  void defaultsCaptureAndRecallOnceAcrossTheWholeToolLoop(boolean beans, Outcome outcome) {
    run(
        beans,
        outcome,
        client -> client.defaultAdvisors(ToolLoopFixtures.toolLoopAdvisor()),
        // The conversation the capture advisor scopes the transcript to, as an application names
        // it for Spring AI's own chat-memory advisors.
        request ->
            request.advisors(a -> a.param(ConversationCaptureAdvisor.CONVERSATION_ID, "demo")),
        () -> {});
  }

  /**
   * One user request through a {@code ChatClient} whose chain {@code chain} completes, with the
   * library's advisors registered recall-before-capture on purpose; {@code request} adds what the
   * chain needs per call and {@code after} makes the chain's own checks.
   */
  static void run(
      boolean beans,
      Outcome outcome,
      UnaryOperator<ChatClient.Builder> chain,
      UnaryOperator<ChatClient.ChatClientRequestSpec> request,
      Runnable after) {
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
              var model = new ToolModel(outcome);
              var game = new GameTool();
              // Deliberately register recall before capture: numeric defaults, not registration
              // order, must put capture around recall and both around the framework's tool loop.
              var client =
                  chain
                      .apply(
                          ChatClient.builder(model)
                              .defaultTools(game)
                              .defaultSystem("You are a board-game assistant."))
                      .defaultAdvisors(recall, capture)
                      .build();
              var spec = request.apply(client.prompt().user("Which game?"));
              switch (outcome) {
                case CALL_SUCCESS -> assertThat(spec.call().content()).isEqualTo("Ticket to Ride.");
                case CALL_FAILURE ->
                    assertThatThrownBy(() -> spec.call().content()).isSameAs(model.failure);
                case STREAM_SUCCESS ->
                    assertThat(spec.stream().content().collectList().block(TIMEOUT))
                        .containsExactly("Ticket to Ride.");
                case STREAM_FAILURE ->
                    assertThatThrownBy(() -> spec.stream().content().collectList().block(TIMEOUT))
                        .isSameAs(model.failure);
                case STREAM_CANCEL -> spec.stream().content().take(1).blockLast(TIMEOUT);
              }
              after.run();
              assertThat(model.calls.get()).as("model rounds: tool call, then answer").isEqualTo(2);
              assertThat(game.calls.get()).as("the tool ran once").isEqualTo(1);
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
}
