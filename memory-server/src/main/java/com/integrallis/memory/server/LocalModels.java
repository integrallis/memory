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

import com.integrallis.memory.api.inference.Reranker;
import com.integrallis.memory.inference.ChatModel;
import com.integrallis.memory.inference.LocalChatModel;
import com.integrallis.memory.inference.LocalReranker;

/**
 * How the server opens a local model when a stage is configured with {@code modeljars:<coordinate>}
 * (#134). Its own bean so a test can answer with a stub and prove the routing and its {@code
 * /api/v1/config} report without loading weights; the server's own bean is {@link #modelJars()}.
 */
public interface LocalModels {

  /**
   * The context bound, in tokens, a local chat stage opens its model under when its {@code
   * memory.server.local-models.<stage>.max-context-length} is unset ({@link LocalContextBounds}):
   * the value #134 S1 measured under. Qwen3.5, the default extraction and summarization model,
   * otherwise sizes each session for its 262,144-token native context and runs out of an 8 GB heap
   * (models#357). Passed per load ({@code ModelLoadOptions.maxContextLength}, ModelJars#277), so it
   * bounds only the model it is passed to and sets no JVM-global property (models#392).
   */
  int CHAT_MAX_CONTEXT_LENGTH = 8192;

  /**
   * A chat model for extraction or summarization, its context bounded to {@code maxContextLength}
   * tokens for this load only.
   */
  ChatModel chat(String configured, int maxContextLength);

  /** A cross-encoder reranker. */
  Reranker reranker(String configured);

  /**
   * ModelJars: {@link LocalChatModel#open(String, int, int)} under the stage's bound, and {@link
   * LocalReranker#open(String)}.
   */
  static LocalModels modelJars() {
    return new LocalModels() {
      @Override
      public ChatModel chat(String configured, int maxContextLength) {
        return bounded(LocalChatModel.open(configured, 1, maxContextLength));
      }

      @Override
      public Reranker reranker(String configured) {
        return LocalReranker.open(configured);
      }
    };
  }

  /**
   * {@code model}, once its runtime reports a context within the bound it was opened with. A bound
   * the runtime did not apply stops the stage rather than letting it run at the native context.
   */
  private static LocalChatModel bounded(LocalChatModel model) {
    var capacity = model.contextCapacity();
    if (capacity > model.maxContextLength()) {
      model.close();
      throw new IllegalStateException(
          "local model "
              + model.id()
              + " was opened with maxContextLength "
              + model.maxContextLength()
              + " but its runtime sized "
              + capacity
              + " tokens (models#392)");
    }
    return model;
  }
}
