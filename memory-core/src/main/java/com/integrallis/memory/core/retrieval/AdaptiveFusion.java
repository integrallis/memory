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

  /** The gate's rule, as {@code /api/v1/config} names it. */
  public static final String RULE = "separation (top-second)/(top-min) per channel";

  /**
   * One channel's gate inputs for one query, and what they gave.
   *
   * @param size how many candidates the channel returned
   * @param top its best score
   * @param second its second-best score; {@code NaN} when it returned fewer than two
   * @param min its lowest score
   * @param separation {@code (top - second) / (top - min)}: 0 for a flat or empty channel, and for
   *     a single candidate, which has no range
   * @param weight the separation normalised over the channels, or the equal share when every
   *     channel is flat
   */
  public record Channel(
      int size, double top, double second, double min, double separation, double weight) {}

  /**
   * The gate for one query: each channel's inputs and weight, in the order the rankings came.
   *
   * @param channels one per ranking
   * @param allFlat every channel's separation was 0, so the non-empty channels share equally
   */
  public record Gate(List<Channel> channels, boolean allFlat) {
    public Gate {
      channels = List.copyOf(channels);
    }
  }

  /**
   * Fuses {@code rankings} into the {@code k} best candidates.
   *
   * @throws IllegalArgumentException if {@code k} is not positive
   */
  @Override
  public List<ScoredId> fuse(List<List<ScoredId>> rankings, int k) {
    Objects.requireNonNull(rankings, "rankings");
    return fuse(rankings, k, gate(rankings));
  }

  /**
   * Each channel's weight from its own score separation for this query: {@code (top - second) /
   * (top - min)}, normalised to sum to 1; a flat or empty channel gets 0, as does a single
   * candidate (it has no range), and when every channel is flat the non-empty ones share equally.
   */
  public static Gate gate(List<List<ScoredId>> rankings) {
    Objects.requireNonNull(rankings, "rankings");
    var separations = new double[rankings.size()];
    var tops = new double[rankings.size()];
    var seconds = new double[rankings.size()];
    var mins = new double[rankings.size()];
    double totalWeight = 0.0;
    for (int i = 0; i < rankings.size(); i++) {
      var ranking = rankings.get(i);
      tops[i] = Double.NaN;
      seconds[i] = Double.NaN;
      mins[i] = Double.NaN;
      if (ranking == null || ranking.isEmpty()) {
        separations[i] = 0.0;
        continue;
      }
      var sorted =
          ranking.stream()
              // Best score first.
              .sorted(Comparator.comparingDouble(ScoredId::score).reversed())
              .toList();
      double top = sorted.get(0).score();
      double min = sorted.stream().mapToDouble(ScoredId::score).min().orElse(top);
      tops[i] = top;
      mins[i] = min;
      double range = top - min;
      if (sorted.size() > 1) {
        seconds[i] = sorted.get(1).score();
      }
      if (range == 0.0 || sorted.size() == 1) {
        // Degenerate (all equal) or single-item. A single item has no range either, so it is
        // weighted 0 too, as this fusion has always done.
        separations[i] = range == 0.0 ? 0.0 : 1.0;
      } else {
        separations[i] = (top - seconds[i]) / range;
      }
      totalWeight += separations[i];
    }

    // Normalise weights so they sum to 1; if every weight is 0, fall back to equal weights.
    var weights = new double[rankings.size()];
    var allFlat = totalWeight == 0.0;
    if (!allFlat) {
      for (int i = 0; i < weights.length; i++) {
        weights[i] = separations[i] / totalWeight;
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
    var channels = new ArrayList<Channel>(rankings.size());
    for (int i = 0; i < rankings.size(); i++) {
      var ranking = rankings.get(i);
      channels.add(
          new Channel(
              ranking == null ? 0 : ranking.size(),
              tops[i],
              seconds[i],
              mins[i],
              separations[i],
              weights[i]));
    }
    return new Gate(channels, allFlat);
  }

  /**
   * Fuses {@code rankings} into the {@code k} best candidates under a gate computed for them by
   * {@link #gate}.
   *
   * @throws IllegalArgumentException if {@code k} is not positive, or the gate is for a different
   *     number of rankings
   */
  public List<ScoredId> fuse(List<List<ScoredId>> rankings, int k, Gate gate) {
    Objects.requireNonNull(rankings, "rankings");
    Objects.requireNonNull(gate, "gate");
    if (k <= 0) {
      throw new IllegalArgumentException("k must be positive: " + k);
    }
    if (gate.channels().size() != rankings.size()) {
      throw new IllegalArgumentException(
          "a gate for " + gate.channels().size() + " rankings, given " + rankings.size());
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
      var weight = gate.channels().get(i).weight();
      var min = ranking.stream().mapToDouble(ScoredId::score).min().orElse(0.0);
      var max = ranking.stream().mapToDouble(ScoredId::score).max().orElse(1.0);
      var range = max - min;
      var counted = new HashSet<String>();
      for (var scored : ranking) {
        var id = scored.id();
        if (counted.add(id)) {
          var norm = range == 0.0 ? 1.0 : (scored.score() - min) / range;
          fused.merge(id, norm * weight, Double::sum);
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
