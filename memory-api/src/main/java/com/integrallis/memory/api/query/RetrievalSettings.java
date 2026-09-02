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

/**
 * The tunable parts of retrieval.
 *
 * <p>These are gathered into one type, and made settable rather than compiled in, because none of
 * them can be chosen correctly by reasoning. The similarity floor is the clearest case: zero is the
 * geometrically principled line for orthogonality, but measured against a real embedding model an
 * unrelated query scores negative against some memories and positive against others, so zero
 * removes only part of the noise. The value that reliably declines to answer has to be measured.
 *
 * <p>{@link #defaults()} are therefore starting points, not settled constants.
 *
 * @param similarityFloor the similarity a memory must exceed to be a semantic candidate at all
 * @param semanticWeight how much of the final ordering is relevance rather than recency, in {@code
 *     [0, 1]}
 * @param overFetch how many candidates each retriever contributes per requested result, so fusion
 *     has more to work with than it returns
 */
public record RetrievalSettings(float similarityFloor, double semanticWeight, int overFetch) {

  public RetrievalSettings {
    if (!Float.isFinite(similarityFloor)) {
      throw new IllegalArgumentException("similarityFloor must be finite: " + similarityFloor);
    }
    if (!(semanticWeight >= 0.0 && semanticWeight <= 1.0)) { // also rejects NaN
      throw new IllegalArgumentException("semanticWeight must be in [0, 1]: " + semanticWeight);
    }
    if (overFetch < 1) {
      throw new IllegalArgumentException("overFetch must be at least 1: " + overFetch);
    }
  }

  /** Starting points, pending measurement. */
  public static RetrievalSettings defaults() {
    return new RetrievalSettings(0.0f, 0.8, 4);
  }

  /** The same settings with a different similarity floor. */
  public RetrievalSettings withSimilarityFloor(float floor) {
    return new RetrievalSettings(floor, semanticWeight, overFetch);
  }

  /** The same settings with a different balance of relevance against recency. */
  public RetrievalSettings withSemanticWeight(double weight) {
    return new RetrievalSettings(similarityFloor, weight, overFetch);
  }
}
