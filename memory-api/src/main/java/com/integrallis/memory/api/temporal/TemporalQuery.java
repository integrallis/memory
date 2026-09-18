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
package com.integrallis.memory.api.temporal;

import java.util.Set;

/**
 * An explicit bitemporal retrieval request. Both time coordinates use the caller's same fixed unit;
 * the conformance fixtures use integer days since 2026-01-01. Limits count records, not tokens.
 */
public record TemporalQuery(
    String question, long validAt, long knownAt, int k, int candidateLimit, String mode) {
  public TemporalQuery {
    if (question == null || question.isBlank()) {
      throw new IllegalArgumentException("Question must be nonempty");
    }
    if (mode == null
        || !Set.of("admitted_hybrid", "projected", "alias", "alias_bm25").contains(mode)) {
      throw new IllegalArgumentException("Unknown structured retrieval mode");
    }
    if (k < 1 || candidateLimit < k) {
      throw new IllegalArgumentException("Require 1 <= k <= candidateLimit");
    }
  }
}
