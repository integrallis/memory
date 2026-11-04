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

  /** A chat model for extraction or summarization. */
  ChatModel chat(String configured);

  /** A cross-encoder reranker. */
  Reranker reranker(String configured);

  /** ModelJars: {@link LocalChatModel#open(String)} and {@link LocalReranker#open(String)}. */
  static LocalModels modelJars() {
    return new LocalModels() {
      @Override
      public ChatModel chat(String configured) {
        return LocalChatModel.open(configured);
      }

      @Override
      public Reranker reranker(String configured) {
        return LocalReranker.open(configured);
      }
    };
  }
}
