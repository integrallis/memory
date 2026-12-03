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

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.ai.chat.client.advisor.api.Advisor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.annotation.Tool;
import reactor.core.publisher.Flux;

/**
 * A scripted tool loop shared by {@link ToolLoopTest} (every supported Spring AI line) and {@code
 * SessionToolLoopTest} (the 2.1 session recipe): a model whose first round asks for a tool and
 * whose second round answers, fails, or streams a partial reply, and asserts in every round that
 * the recalled memory is in the system prompt.
 */
final class ToolLoopFixtures {

  private ToolLoopFixtures() {}

  enum Outcome {
    CALL_SUCCESS,
    CALL_FAILURE,
    STREAM_SUCCESS,
    STREAM_FAILURE,
    STREAM_CANCEL
  }

  /**
   * The framework's advisor-level tool loop on the line under test. {@code ToolCallAdvisor} is on
   * 1.1, 2.0 and 2.1, but deprecated for removal since 2.0.0 in favour of {@code
   * ToolCallingAdvisor}, which 1.1 does not have (both read in the spring-ai-client-chat jars of
   * 1.1.8, 2.0.0 and 2.1.0); -Werror refuses the deprecated one on 2.x, so the newest present is
   * chosen at run time.
   */
  static Advisor toolLoopAdvisor() {
    for (var name :
        List.of(
            "org.springframework.ai.chat.client.advisor.ToolCallingAdvisor",
            "org.springframework.ai.chat.client.advisor.ToolCallAdvisor")) {
      try {
        var builder = Class.forName(name).getMethod("builder").invoke(null);
        var build = builder.getClass().getMethod("build");
        build.setAccessible(true);
        return (Advisor) build.invoke(builder);
      } catch (ClassNotFoundException absent) {
        // Not on this line: try the older name.
      } catch (ReflectiveOperationException e) {
        throw new IllegalStateException("cannot build " + name, e);
      }
    }
    throw new IllegalStateException("no advisor-level tool loop on this Spring AI line");
  }

  static final class GameTool {
    final AtomicInteger calls = new AtomicInteger();

    @Tool(description = "Returns the favorite game")
    public String favoriteGame() {
      calls.incrementAndGet();
      return "Ticket to Ride";
    }
  }

  static final class ToolModel implements ChatModel {
    final AtomicInteger calls = new AtomicInteger();
    final RuntimeException failure = new IllegalStateException("second model round failed");
    private final Outcome outcome;

    ToolModel(Outcome outcome) {
      this.outcome = outcome;
    }

    // The advisor-level tool loop needs tool-calling options. Spring AI 1.1 reads them from
    // getDefaultOptions(); 2.0 added getOptions() beside it (spring-ai-model 1.1.8, 2.0.0, 2.1.0).
    // No @Override, since 1.1 has no getOptions(); getDefaultOptions() is deprecated for removal
    // from 2.0.0, hence the suppression, which 1.1 does not need.

    public ChatOptions getOptions() {
      return ToolCallingChatOptions.builder().build();
    }

    @SuppressWarnings("removal")
    public ChatOptions getDefaultOptions() {
      return getOptions();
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
