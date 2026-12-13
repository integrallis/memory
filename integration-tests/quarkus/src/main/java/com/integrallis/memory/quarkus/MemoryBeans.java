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
package com.integrallis.memory.quarkus;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.langchain4j.MemoryChatMemoryStore;
import com.integrallis.memory.langchain4j.MemoryToolProvider;
import com.integrallis.memory.mcp.MemoryTools;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.service.tool.ToolProvider;
import dev.langchain4j.store.memory.chat.ChatMemoryStore;
import jakarta.enterprise.inject.Disposes;
import jakarta.enterprise.inject.Produces;
import jakarta.inject.Singleton;
import java.time.Clock;

/** A caller-bound application fixture; no hosted model, network inference or downloaded weights. */
@Singleton
public class MemoryBeans {
  @Produces
  @Singleton
  Memory memory() {
    return Memory.builder()
        .embedder(
            new Embedder() {
              public float[] embed(String text) {
                return new float[] {1, 0};
              }

              public int dimension() {
                return 2;
              }
            })
        .build();
  }

  void close(@Disposes Memory memory) {
    memory.close();
  }

  @Produces
  @Singleton
  ChatMemoryStore history(Memory memory) {
    return new MemoryChatMemoryStore(
        memory.sessions(), MemoryChatMemoryStore.defaultScopes("acme", "alice"));
  }

  @Produces
  @Singleton
  ToolProvider tools(Memory memory) {
    var catalog =
        new MemoryTools(
            memory,
            "acme",
            Clock.systemUTC(),
            (tenant, user, agent) -> {
              if (!user.equals("alice") || (agent != null && !agent.isBlank())) {
                throw new SecurityException("caller binding refused");
              }
              return Principal.user("alice", "acme");
            });
    return new MemoryToolProvider(catalog.specs());
  }

  public static final class ModelSupplier implements java.util.function.Supplier<ChatModel> {
    @Override
    public ChatModel get() {
      return new ChatModel() {
        public ChatResponse doChat(ChatRequest request) {
          var last = request.messages().getLast();
          if (last instanceof ToolExecutionResultMessage result) {
            return ChatResponse.builder().aiMessage(AiMessage.from(result.text())).build();
          }
          var user = ((UserMessage) last).singleText().contains("forged") ? "bob" : "alice";
          var call =
              ToolExecutionRequest.builder()
                  .id("memory-call")
                  .name("memory_store")
                  .arguments("{\"userId\":\"" + user + "\",\"text\":\"Alice prefers tea.\"}")
                  .build();
          return ChatResponse.builder().aiMessage(AiMessage.from(call)).build();
        }
      };
    }
  }
}
