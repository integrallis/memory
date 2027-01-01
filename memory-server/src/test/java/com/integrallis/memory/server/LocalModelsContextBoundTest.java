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
package com.integrallis.memory.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.abort;

import com.integrallis.memory.inference.LocalChatModel;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * models#392: the server's own route to a local chat model, {@link LocalModels#modelJars()}, opens
 * it bounded to {@link LocalModels#CHAT_MAX_CONTEXT_LENGTH} per load. That it sets no JVM-global
 * property is memory-inference's LocalChatModelContextBoundTest and NoGlobalContextPropertyTest.
 * Qwen3 0.6B, already on the server's classpath, has a 40,960-token native context, so a capacity
 * of 8192 can only come from the bound.
 */
// Opens real weights: runs alone in realWeightsTest (memory-server/build.gradle.kts).
@Tag("real-weights")
class LocalModelsContextBoundTest {

  private static final String QWEN3_0_6B =
      "modeljars:org.modeljars.huggingface:ggml-org.qwen3-0.6b-gguf.q4_0:3.0.0-q4_0.1";

  @Test
  void theServerOpensALocalChatModelUnderItsOwnPerLoadBound() {
    LocalChatModel model;
    try {
      model =
          (LocalChatModel)
              LocalModels.modelJars().chat(QWEN3_0_6B, LocalModels.CHAT_MAX_CONTEXT_LENGTH);
    } catch (RuntimeException | LinkageError e) {
      if (System.getenv("CI") != null
          || "true".equals(System.getenv("MEMORY_FETCH_TEST_WEIGHTS"))) {
        throw new IllegalStateException("required chat fixture could not load: " + QWEN3_0_6B, e);
      }
      abort("chat fixture unavailable: " + QWEN3_0_6B + ": " + e);
      return;
    }
    try (model) {
      assertThat(model.contextCapacity()).isEqualTo(LocalModels.CHAT_MAX_CONTEXT_LENGTH);
      assertThat(model.maxContextLength()).isEqualTo(LocalModels.CHAT_MAX_CONTEXT_LENGTH);
    }
  }
}
