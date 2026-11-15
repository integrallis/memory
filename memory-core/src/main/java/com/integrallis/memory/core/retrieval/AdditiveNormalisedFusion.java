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
 * Combines several ranked result lists into one by normalising each retriever's scores to [0, 1]
 * and summing them (#71). Unlike {@link ReciprocalRankFusion}, this uses the retrievers' raw
 * scores, not their ranks.
 *
 * <p>Normalisation per list: {@code score_norm = (score - min) / (max - min)}. A single-item list
 * receives score 1.0. The normalised scores are summed across retrievers; a candidate omitted by a
 * retriever contributes 0 from that retriever.
 *
 * <p>Ties break on identifier, so repeated fusions of the same inputs cannot disagree.
 */
public final class AdditiveNormalisedFusion implements Fusion {

  /**
   * Fuses {@code rankings} into the {@code k} best candidates, highest fused score first.
   *
   * <p>A candidate need not appear in every ranking; it simply accrues no contribution from the
   * rankings that omit it. If a ranking repeats an identifier, only its best score counts.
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
      if (ranking.isEmpty()) {
        continue;
      }
      var min = ranking.stream().mapToDouble(ScoredId::score).min().orElse(0.0);
      var max = ranking.stream().mapToDouble(ScoredId::score).max().orElse(1.0);
      var range = max - min;
      var counted = new HashSet<String>();
      for (var scored : ranking) {
        var id = scored.id();
        // Only the best score for an id contributes.
        if (counted.add(id)) {
          var norm = range == 0.0 ? 1.0 : (scored.score() - min) / range;
          fused.merge(id, norm, Double::sum);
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
