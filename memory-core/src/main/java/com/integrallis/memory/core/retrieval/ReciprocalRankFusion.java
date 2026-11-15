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
package com.integrallis.memory.core.retrieval;

import com.integrallis.memory.api.query.Fusion;
import com.integrallis.memory.api.query.ScoredId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Combines several ranked result lists into one, scoring each candidate by the sum of its
 * reciprocal ranks: {@code score(d) = Σᵢ 1 / (k + rankᵢ(d))}.
 *
 * <p>Fusion deliberately reads only <em>position</em>, never the retrievers' scores. A vector
 * similarity and a keyword relevance are on incomparable scales — normalising them against each
 * other requires assumptions about their distributions that do not hold — so rank is the only
 * signal that can be combined honestly. The consequence is the useful one: a memory that both
 * retrievers rank well outranks a memory that one retriever ranks first and the other does not
 * return at all.
 *
 * <p>The smoothing constant {@code k} (60 by default, the value from the original TREC work) damps
 * the advantage of the very top ranks, so a single retriever cannot dominate the fused ordering on
 * the strength of one confident hit.
 *
 * <p>Ties break on identifier, so repeated fusions of the same inputs cannot disagree.
 */
public final class ReciprocalRankFusion implements Fusion {

  /** The conventional smoothing constant. */
  public static final int DEFAULT_SMOOTHING = 60;

  private final int smoothing;

  /** Fusion with the conventional smoothing constant of {@value #DEFAULT_SMOOTHING}. */
  public ReciprocalRankFusion() {
    this(DEFAULT_SMOOTHING);
  }

  /**
   * Fusion with an explicit smoothing constant: larger flattens the contribution of top ranks,
   * smaller sharpens it.
   *
   * @throws IllegalArgumentException if {@code smoothing} is not positive
   */
  public ReciprocalRankFusion(int smoothing) {
    if (smoothing <= 0) {
      throw new IllegalArgumentException("smoothing must be positive: " + smoothing);
    }
    this.smoothing = smoothing;
  }

  /**
   * Fuses {@code rankings} into the {@code k} best candidates, highest fused score first.
   *
   * <p>A candidate need not appear in every ranking; it simply accrues no contribution from the
   * rankings that omit it. If a ranking repeats an identifier, only its best position counts.
   *
   * @throws IllegalArgumentException if {@code k} is not positive
   */
  public List<ScoredId> fuse(List<List<ScoredId>> rankings, int k) {
    Objects.requireNonNull(rankings, "rankings");
    if (k <= 0) {
      throw new IllegalArgumentException("k must be positive: " + k);
    }

    Map<String, Double> fused = new HashMap<>();
    for (var ranking : rankings) {
      Objects.requireNonNull(ranking, "ranking");
      var counted = new HashSet<String>();
      for (var position = 0; position < ranking.size(); position++) {
        var id = ranking.get(position).id();
        // Only the best position for an id contributes, so a repeated id cannot double-count.
        if (counted.add(id)) {
          fused.merge(id, 1.0 / (smoothing + position + 1L), Double::sum);
        }
      }
    }

    var results = new ArrayList<ScoredId>(fused.size());
    fused.forEach((id, score) -> results.add(new ScoredId(id, score.floatValue())));
    results.sort(
        Comparator.comparingDouble(ScoredId::score).reversed().thenComparing(ScoredId::id));
    return List.copyOf(results.subList(0, Math.min(k, results.size())));
  }
}
