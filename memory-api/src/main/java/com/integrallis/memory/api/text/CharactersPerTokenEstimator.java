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

import java.util.Objects;

/**
 * Default token estimator: 4 characters per token. The heuristic is what {@link
 * com.integrallis.memory.api.model.WorkingMemory#estimatedTokens()} already uses, so a budget
 * declared in tokens means the same thing everywhere.
 */
public final class CharactersPerTokenEstimator implements TokenEstimator {

  private final int divisor;

  public CharactersPerTokenEstimator() {
    this(4);
  }

  public CharactersPerTokenEstimator(int divisor) {
    if (divisor < 1) {
      throw new IllegalArgumentException("divisor must be positive: " + divisor);
    }
    this.divisor = divisor;
  }

  @Override
  public int estimateTokens(String text) {
    Objects.requireNonNull(text, "text");
    return (text.length() + divisor - 1) / divisor;
  }
}
