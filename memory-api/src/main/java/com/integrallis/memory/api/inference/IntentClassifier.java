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
package com.integrallis.memory.api.inference;

/**
 * Classifies a query string into one of the retrieval {@link Intent}s. The classification may be
 * heuristic (keyword-based rules, no model) or model-backed, and it is deliberately lightweight: it
 * runs before every recall, so latency matters.
 *
 * <p>Issue #391.
 */
@FunctionalInterface
public interface IntentClassifier {

  /**
   * Classifies the given query text.
   *
   * @param query the user's query, already normalised (trimmed, not empty)
   * @return the intent; never {@code null}
   */
  Intent classify(String query);
}
