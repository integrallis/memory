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
package com.integrallis.memory.bench.reader;

import java.util.List;
import java.util.Map;

/** What the local reader serves: one generation model and, optionally, one embedding model. */
public interface ReaderBackend extends AutoCloseable {

  /**
   * The id requests name the model by: its ModelJars marker coordinate.
   *
   * @return the id
   */
  String id();

  /**
   * What the result files record for this model: the coordinate, the runtime route and the jars
   * that were actually loaded.
   *
   * @return a JSON-ready description
   */
  Map<String, Object> describe();

  /**
   * One completion.
   *
   * @param request the validated request
   * @return the completion
   */
  Completion complete(ChatRequest request);

  @Override
  default void close() {}

  /**
   * One completion's text and accounting.
   *
   * @param text the generated text, a leading reasoning block removed
   * @param promptTokens tokens prefilled, as the runtime counted them
   * @param completionTokens tokens generated, as the runtime counted them
   * @param finishReason {@code stop} or {@code length}
   * @param stopReason the runtime's own stop reason, or {@code null} when it reported none
   * @param strippedThinking whether a leading reasoning block was removed
   */
  record Completion(
      String text,
      int promptTokens,
      int completionTokens,
      String finishReason,
      String stopReason,
      boolean strippedThinking) {}

  /** An embedding model. */
  interface Embeddings extends AutoCloseable {

    /**
     * The id requests name the model by: its ModelJars marker coordinate.
     *
     * @return the id
     */
    String id();

    /**
     * What the result files record for this model.
     *
     * @return a JSON-ready description
     */
    Map<String, Object> describe();

    /**
     * Embeds every input, in order.
     *
     * @param inputs the texts
     * @return one vector per text
     */
    List<float[]> embedAll(List<String> inputs);

    @Override
    default void close() {}
  }
}
