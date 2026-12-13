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

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.mcp.MemoryToolSpec;
import com.integrallis.memory.mcp.MemoryTools;
import com.integrallis.memory.mcp.ToolAnswers;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.tool.ToolProviderRequest;
import java.time.Clock;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

// These accessors are the common API across the supported 1.6, 1.17 and 1.23 lines.
@SuppressWarnings("deprecation")
class MemoryToolProviderTest {
  interface Assistant {
    String chat(String text);
  }

  private static final Embedder EMBEDDER =
      new Embedder() {
        public float[] embed(String text) {
          return new float[] {1, 0};
        }

        public int dimension() {
          return 2;
        }
      };

  @Test
  void aiServicesUsesTheCatalogAndItsHostBoundCaller() {
    try (var memory = Memory.builder().embedder(EMBEDDER).build()) {
      var calls = new AtomicInteger();
      var catalog =
          new MemoryTools(
              memory,
              "acme",
              Clock.systemUTC(),
              (tenant, user, agent) -> {
                if (!user.equals("alice") || (agent != null && !agent.isBlank())) {
                  throw new SecurityException("private principal information");
                }
                return Principal.user("alice", "acme");
              });
      var provider = new MemoryToolProvider(catalog.specs());
      var registered =
          provider.provideTools(
              new ToolProviderRequest(
                  "conversation", dev.langchain4j.data.message.UserMessage.from("request")));
      assertThat(registered.tools()).hasSize(catalog.specs().size());
      var store = registered.toolSpecificationByName("memory_store");
      assertThat(store.parameters().required()).containsExactly("text", "userId");
      assertThat(store.parameters().properties().get("text").description())
          .isEqualTo("The information to remember");
      assertThat(store.parameters().additionalProperties()).isFalse();

      ChatModel model =
          new ChatModel() {
            public ChatResponse doChat(ChatRequest request) {
              assertThat(request.toolSpecifications()).contains(store);
              if (calls.getAndIncrement() == 0) {
                return ChatResponse.builder()
                    .aiMessage(
                        AiMessage.from(
                            call(
                                "memory_store",
                                "{\"userId\":\"alice\",\"text\":\"Alice prefers tea.\"}")))
                    .build();
              }
              var result = (ToolExecutionResultMessage) request.messages().getLast();
              assertThat(result.text()).startsWith("Stored memory ");
              return ChatResponse.builder().aiMessage(AiMessage.from("Remembered.")).build();
            }
          };
      assertThat(
              AiServices.builder(Assistant.class)
                  .chatModel(model)
                  .toolProvider(provider)
                  .build()
                  .chat("Remember my preference"))
          .isEqualTo("Remembered.");
      assertThat(memory.engine().records(MemoryScope.of("acme", "alice")))
          .extracting(r -> r.content())
          .containsExactly("Alice prefers tea.");
      var denied =
          registered
              .toolExecutorByName("memory_store")
              .execute(call("memory_store", "{\"userId\":\"bob\",\"text\":\"forged\"}"), "alice");
      assertThat(denied).startsWith("Cannot do that:").doesNotContain("private principal");
      assertThat(memory.engine().records(MemoryScope.of("acme", "bob"))).isEmpty();
    }
  }

  @Test
  void malformedOrAmbiguousArgumentsNeverReachTheTool() {
    var calls = new AtomicInteger();
    var spec =
        new MemoryToolSpec(
            "probe",
            "probe",
            List.of(MemoryToolSpec.Parameter.required("userId", "string", "caller")),
            args -> {
              calls.incrementAndGet();
              return "ok";
            });
    var executor =
        new MemoryToolProvider(List.of(spec))
            .provideTools(
                new ToolProviderRequest(
                    "conversation", dev.langchain4j.data.message.UserMessage.from("request")))
            .toolExecutorByName("probe");
    for (String json :
        List.of(
            "[]",
            "null",
            "{",
            "{} {}",
            "{}",
            "{\"userId\":null}",
            "{\"userId\":3}",
            "{\"userId\":\"a\",\"userId\":\"b\"}",
            "{\"userId\":\"a\",\"extra\":true}")) {
      assertThat(executor.execute(call("probe", json), "a")).startsWith("Cannot do that:");
    }
    assertThat(calls).hasValue(0);
    assertThat(executor.execute(call("probe", "{\"userId\":\"a\"}"), "ignored")).isEqualTo("ok");
    assertThat(calls).hasValue(1);
  }

  @Test
  void preservesCatalogRefusalsButHidesUnexpectedHandlerFailures() {
    var refused =
        new MemoryToolSpec("refused", "refused", List.of(), args -> "Not stored: quota exceeded");
    var failed =
        new MemoryToolSpec(
            "failed",
            "failed",
            List.of(),
            args -> {
              throw new IllegalStateException("/private/store");
            });
    var result =
        new MemoryToolProvider(List.of(refused, failed))
            .provideTools(
                new ToolProviderRequest(
                    "conversation", dev.langchain4j.data.message.UserMessage.from("request")));
    assertThat(result.toolExecutorByName("refused").execute(call("refused", "{}"), "a"))
        .isEqualTo("Not stored: quota exceeded");
    assertThat(result.toolExecutorByName("failed").execute(call("failed", "{}"), "a"))
        .isEqualTo(ToolAnswers.FAILED);
    assertThatThrownBy(() -> new MemoryToolProvider(List.of(refused, refused)))
        .isInstanceOf(IllegalArgumentException.class);
  }

  private static ToolExecutionRequest call(String name, String args) {
    return ToolExecutionRequest.builder().id("tool-1").name(name).arguments(args).build();
  }
}
