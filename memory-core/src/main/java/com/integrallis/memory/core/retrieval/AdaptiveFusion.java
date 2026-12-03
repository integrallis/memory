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
 * Query-dependent weighted fusion that trusts channels whose rank-1 stands clear of the rest more
 * than channels whose scores are flat (#12).
 *
 * <p>For each channel the weight is {@code (top - second) / (top - min)}: a degenerate list where
 * all scores are equal receives weight 0; a list whose first result is far ahead of every other
 * receives weight close to 1. Weights are normalised to sum to 1 before use.
 *
 * <p>A candidate omitted by a channel accrues no contribution from that channel. A channel weighted
 * 0 still contributes its candidates, at score 0 from that channel, so the fused set is always the
 * union of the inputs truncated to k. Ties break on identifier.
 */
public final class AdaptiveFusion implements Fusion {

  /**
   * Fuses {@code rankings} into the {@code k} best candidates.
   *
   * @throws IllegalArgumentException if {@code k} is not positive
   */
  @Override
  public List<ScoredId> fuse(List<List<ScoredId>> rankings, int k) {
    Objects.requireNonNull(rankings, "rankings");
    if (k <= 0) {
      throw new IllegalArgumentException("k must be positive: " + k);
    }

    // Compute per-channel weight from score separation.
    var weights = new double[rankings.size()];
    double totalWeight = 0.0;
    for (int i = 0; i < rankings.size(); i++) {
      var ranking = rankings.get(i);
      if (ranking == null || ranking.isEmpty()) {
        weights[i] = 0.0;
        continue;
      }
      var sorted =
          ranking.stream()
              // Best score first.
              .sorted(Comparator.comparingDouble(ScoredId::score).reversed())
              .toList();
      double top = sorted.get(0).score();
      double min = sorted.stream().mapToDouble(ScoredId::score).min().orElse(top);
      double range = top - min;
      if (range == 0.0 || sorted.size() == 1) {
        // Degenerate (all equal) or single-item: the latter is fully discriminating.
        weights[i] = range == 0.0 ? 0.0 : 1.0;
      } else {
        double second = sorted.get(1).score();
        weights[i] = (top - second) / range;
      }
      totalWeight += weights[i];
    }

    // Normalise weights so they sum to 1; if every weight is 0, fall back to equal weights.
    if (totalWeight > 0.0) {
      for (int i = 0; i < weights.length; i++) {
        weights[i] /= totalWeight;
      }
    } else {
      int nonEmpty = 0;
      for (var r : rankings) {
        if (r != null && !r.isEmpty()) {
          nonEmpty++;
        }
      }
      if (nonEmpty > 0) {
        double fallback = 1.0 / nonEmpty;
        for (int i = 0; i < rankings.size(); i++) {
          if (rankings.get(i) != null && !rankings.get(i).isEmpty()) {
            weights[i] = fallback;
          }
        }
      }
    }

    // Weighted additive fusion using min-max normalisation per channel.
    Map<String, Double> fused = new HashMap<>();
    for (int i = 0; i < rankings.size(); i++) {
      var ranking = rankings.get(i);
      // A zero weight ranks a channel's candidates last; it never removes them. Skipping the
      // channel here once dropped every candidate only it had found, so recall returned fewer than
      // k although k had matched (PR #451 review).
      if (ranking == null || ranking.isEmpty()) {
        continue;
      }
      var min = ranking.stream().mapToDouble(ScoredId::score).min().orElse(0.0);
      var max = ranking.stream().mapToDouble(ScoredId::score).max().orElse(1.0);
      var range = max - min;
      var counted = new HashSet<String>();
      for (var scored : ranking) {
        var id = scored.id();
        if (counted.add(id)) {
          var norm = range == 0.0 ? 1.0 : (scored.score() - min) / range;
          fused.merge(id, norm * weights[i], Double::sum);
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
