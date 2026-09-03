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
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The Spring AI face of the in-process model: the family's own adapter, dogfooded.
 *
 * <p>{@code ModelsSpringAiChatModel} is the {@code models-spring-ai} adapter every application
 * would use; the workbench uses it the same way, over the rig's model, with the chat template the
 * model's qualification declares. The delegate is lazy so boot never blocks on model loading — the
 * first chat request pays for warmth if the background warm-up has not finished.
 */
@Configuration
public class WorkbenchConfig {

  @Bean
  public ChatModel chatModel(MemoryRig rig) {
    var delegate = new AtomicReference<ModelsSpringAiChatModel>();
    return new ChatModel() {
      private ModelsSpringAiChatModel resolved() {
        var model = delegate.get();
        if (model == null) {
          model =
              new ModelsSpringAiChatModel(
                  rig.chatModel(),
                  ChatTemplate.CHATML,
                  SamplingOptions.builder()
                      .temperature(0.0f)
                      .maxTokens(220)
                      .stopSequence("<|im_end|>")
                      .build());
          delegate.compareAndSet(null, model);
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
