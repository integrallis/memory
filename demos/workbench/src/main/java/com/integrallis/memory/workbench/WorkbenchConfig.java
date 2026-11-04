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

import com.integrallis.memory.inference.ModelRef;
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
 * <p>Local by default (#201): the family's own {@code models-spring-ai} adapter serves the
 * in-process model and the demo is fully self-contained, slower and blunter but requiring nothing.
 * A hosted model is an explicit opt-in, named with its provider prefix in {@code
 * WORKBENCH_CHAT_MODEL} (for example {@code openai:gpt-5.4-mini}, which also needs {@code
 * OPENAI_API_KEY}). A key in the environment no longer selects the hosted tier by itself, and a
 * value without a provider prefix is refused at startup by the same rule the server applies ({@link
 * ModelRef}).
 *
 * <p>Memory itself never leaves the process either way: embeddings, extraction and storage are
 * in-process regardless of which model talks. This split — cheap local capability for mechanical
 * work, a routed frontier model only where conversation quality earns it — is the models-router
 * thesis expressed at the bean level; full router integration (remote candidates in the routing
 * catalog) is a recorded follow-up in the models project.
 */
@Configuration
public class WorkbenchConfig {

  /** The setting that opts the workbench's chat into a hosted model. */
  static final String SETTING = "WORKBENCH_CHAT_MODEL";

  @Bean
  public ChatModel chatModel(MemoryRig rig) {
    var hosted = hostedChoice(System.getenv());
    if (hosted.isPresent()) {
      var model = hosted.get().id();
      System.out.println("[workbench] chat tier: OpenAI " + model + " (memory stays in-process)");
      return OpenAiChatModel.builder()
          .openAiClient(
              OpenAIOkHttpClient.builder().apiKey(System.getenv("OPENAI_API_KEY")).build())
          .options(OpenAiChatOptions.builder().model(model).temperature(0.2).build())
          .build();
    }
    System.out.println("[workbench] chat tier: in-process (" + SETTING + " names no hosted model)");
    return lazyInProcess(rig);
  }

  /**
   * The hosted model the environment opts into, or empty for the in-process tier. Refuses a bare
   * id, a local coordinate (the in-process model is fixed by the rig, so naming another would be a
   * setting that silently does nothing), the retired {@code OPENAI_CHAT_MODEL}, and a hosted model
   * without its key.
   */
  static java.util.Optional<ModelRef> hostedChoice(java.util.Map<String, String> environment) {
    if (environment.containsKey("OPENAI_CHAT_MODEL")) {
      throw new IllegalArgumentException(
          "OPENAI_CHAT_MODEL is no longer read: the workbench is local by default (#201). To opt"
              + " into a hosted model set "
              + SETTING
              + "=openai:"
              + environment.get("OPENAI_CHAT_MODEL"));
    }
    var configured = environment.get(SETTING);
    if (configured == null || configured.isBlank()) {
      return java.util.Optional.empty();
    }
    var ref = ModelRef.parse(SETTING, configured);
    if (ref.local()) {
      throw new IllegalArgumentException(
          SETTING
              + " names a local model, but the workbench's in-process model is the rig's own;"
              + " unset "
              + SETTING
              + " to use it");
    }
    var key = environment.get("OPENAI_API_KEY");
    if (key == null || key.isBlank()) {
      throw new IllegalStateException(
          SETTING + "=" + configured + " needs OPENAI_API_KEY in the environment");
    }
    return java.util.Optional.of(ref);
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
