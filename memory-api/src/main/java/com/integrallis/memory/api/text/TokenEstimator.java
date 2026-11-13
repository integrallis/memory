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
package com.integrallis.memory.api.text;

/**
 * Heuristic token counting — deliberately approximate. Working memory and retrieval make budget
 * decisions early and fast; precision comes from an actual tokenizer later, if the caller wants it.
 */
@FunctionalInterface
public interface TokenEstimator {
  /** Returns the estimated number of tokens in the given text. */
  int estimateTokens(String text);
}
