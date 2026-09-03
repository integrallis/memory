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
package com.integrallis.memory.workbench;

import com.integrallis.models.api.SamplingOptions;
import com.integrallis.models.runtime.chat.ChatTemplate;
import com.integrallis.models.spring.ai.ModelsSpringAiChatModel;
import com.openai.client.okhttp.OpenAIOkHttpClient;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The chat model behind the workbench, chosen by tier.
 *
 * <p>With an {@code OPENAI_API_KEY} in the environment, conversational quality and latency come
 * from OpenAI ({@code OPENAI_CHAT_MODEL}, defaulting to a small frontier model); without one, the
 * family's own {@code models-spring-ai} adapter serves the in-process model and the demo remains
 * fully self-contained — slower and blunter, but requiring nothing.
 *
 * <p>Memory itself never leaves the process either way: embeddings, extraction and storage are
 * in-process regardless of which model talks. This split — cheap local capability for mechanical
 * work, a routed frontier model only where conversation quality earns it — is the models-router
 * thesis expressed at the bean level; full router integration (remote candidates in the routing
 * catalog) is a recorded follow-up in the models project.
 */
@Configuration
public class WorkbenchConfig {

  @Bean
  public ChatModel chatModel(MemoryRig rig) {
    var apiKey = System.getenv("OPENAI_API_KEY");
    if (apiKey != null && !apiKey.isBlank()) {
      var model = System.getenv().getOrDefault("OPENAI_CHAT_MODEL", "gpt-5.4-mini");
      System.out.println("[workbench] chat tier: OpenAI " + model + " (memory stays in-process)");
      return OpenAiChatModel.builder()
          .openAiClient(OpenAIOkHttpClient.builder().apiKey(apiKey).build())
          .options(OpenAiChatOptions.builder().model(model).temperature(0.2).build())
          .build();
    }
    System.out.println("[workbench] chat tier: in-process (no OPENAI_API_KEY)");
    return lazyInProcess(rig);
  }

  /** The in-process fallback, resolved on first use so boot never blocks on model loading. */
  private static ChatModel lazyInProcess(MemoryRig rig) {
    var delegate = new AtomicReference<ModelsSpringAiChatModel>();
    return new ChatModel() {
      private ModelsSpringAiChatModel resolved() {
        var model = delegate.get();
        if (model == null) {
          delegate.compareAndSet(
              null,
              new ModelsSpringAiChatModel(
                  rig.chatModel(),
                  ChatTemplate.CHATML,
                  SamplingOptions.builder()
                      .temperature(0.0f)
                      .maxTokens(220)
                      .stopSequence("<|im_end|>")
                      .build()));
          model = delegate.get();
        }
        return model;
      }

      @Override
      public ChatResponse call(Prompt prompt) {
        return resolved().call(prompt);
      }

      @Override
      public reactor.core.publisher.Flux<ChatResponse> stream(Prompt prompt) {
        return resolved().stream(prompt);
      }
    };
  }
}
