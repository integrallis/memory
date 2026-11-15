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
package com.integrallis.memory.inference;

/**
 * A model that answers a system instruction and a user message with text: the one shape the
 * memory's extraction and summarization prompts need, so one prompt serves a local model and a
 * hosted one alike and the two cannot drift apart in what they ask (#134).
 */
public interface ChatModel {

  /**
   * What answered: {@code modeljars:<coordinate>} for a local model, a dated id for a hosted one.
   */
  String id();

  /**
   * Where a completion runs, for {@code /api/v1/config}: for a local model the ModelJars backend
   * and chat template its qualification selected. A model that cannot say reports {@code
   * unreported} rather than a guess.
   */
  default String route() {
    return "unreported";
  }

  /**
   * The model's answer.
   *
   * @param maxTokens the output cap; zero or less means the implementation's default
   */
  String complete(String system, String user, int maxTokens);

  /**
   * Batch completions over the same system instruction with multiple user texts.
   *
   * <p>The default implementation is sequential per-text calls; a local model may override with a
   * shared-prefix backend that pre-fills the system prompt once and forks per-text (#32).
   *
   * @param users one user text per completion to run
   * @return answers in the same order as {@code users}
   */
  default java.util.List<String> completeBatch(
      String system, java.util.List<String> users, int maxTokens) {
    return users.stream().map(u -> complete(system, u, maxTokens)).toList();
  }

  /**
   * Counts tokens in {@code text} using this model's own tokenizer, for measurements that must
   * agree with what the model counts (#21). A model that cannot tokenise returns zero so the
   * measurement is visibly incomplete rather than silently wrong.
   */
  default int tokenCount(String text) {
    return 0;
  }
}
