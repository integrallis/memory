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
package com.integrallis.memory.api.query;

import java.util.Objects;

/**
 * A retrieval candidate: the identifier of a memory and the score that surfaced it. Higher scores
 * rank first.
 *
 * <p>Scores are only comparable within a single retriever's result list — a vector similarity and a
 * keyword relevance are on different scales. Fusion across retrievers is rank-based for exactly
 * that reason.
 *
 * @param id the memory identifier
 * @param score the retriever's score; must be finite
 */
public record ScoredId(String id, float score) {

  public ScoredId {
    Objects.requireNonNull(id, "id");
    if (id.isBlank()) {
      throw new IllegalArgumentException("id must not be blank");
    }
    if (!Float.isFinite(score)) {
      throw new IllegalArgumentException("score must be finite: " + score);
    }
  }
}
