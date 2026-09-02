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

import com.integrallis.memory.api.query.ScoredId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;

/**
 * Re-orders ranked candidates to trade a little relevance for variety.
 *
 * <p>Ranking by relevance alone will happily return five phrasings of the same memory and no second
 * perspective — which is wasteful when the results become an agent's context, since every duplicate
 * costs tokens that a different memory could have used. At each step this picks the candidate with
 * the best balance of {@code λ · relevance − (1 − λ) · similarity to what is already chosen}, so
 * the first pick is always the most relevant and later picks are penalised for repeating it.
 *
 * <p>{@code λ = 1} is pure relevance and preserves the incoming order; {@code λ = 0} ignores
 * relevance entirely and spreads out.
 *
 * <p><b>Relevance is taken from a candidate's position, not its score.</b> The classical
 * formulation uses the same similarity function for both terms — cosine to the query and cosine
 * between documents — which is what makes λ a meaningful trade. Candidates here arrive ranked by
 * fusion, whose scores are sums of reciprocal ranks: a quantity whose scale is an artifact of how
 * many retrievers agreed, with no meaningful zero and not comparable to a cosine. Rescaling those
 * scores would only disguise that. Position is what fusion actually determines, it normalises to
 * {@code [0, 1]} without assuming anything, and it keeps the lexical retriever's contribution —
 * which computing relevance as cosine to the query would discard.
 *
 * <p>The selected candidates keep their original scores. This re-orders and selects; it does not
 * restate what the retrievers found, so the returned scores are no longer monotonically decreasing.
 */
public final class MaximalMarginalRelevance {

  private final double lambda;

  /**
   * @param lambda how much to weigh relevance against variety, in {@code [0, 1]}
   */
  public MaximalMarginalRelevance(double lambda) {
    if (!(lambda >= 0.0 && lambda <= 1.0)) { // also rejects NaN
      throw new IllegalArgumentException("lambda must be in [0, 1]: " + lambda);
    }
    this.lambda = lambda;
  }

  /**
   * Chooses up to {@code k} of {@code ranked}, balancing relevance against difference from what has
   * already been chosen.
   *
   * <p>A candidate the index no longer holds a vector for is treated as maximally different rather
   * than dropped: it was ranked by a retriever, and a missing embedding is not evidence against it.
   *
   * @throws IllegalArgumentException if {@code k} is not positive
   */
  public List<ScoredId> select(
      List<ScoredId> ranked, Function<String, Optional<float[]>> vectors, int k) {
    Objects.requireNonNull(ranked, "ranked");
    Objects.requireNonNull(vectors, "vectors");
    if (k <= 0) {
      throw new IllegalArgumentException("k must be positive: " + k);
    }
    if (ranked.isEmpty()) {
      return List.of();
    }

    var relevance = relevanceByPosition(ranked);
    var remaining = new ArrayList<>(ranked);
    var selected = new ArrayList<ScoredId>(Math.min(k, ranked.size()));
    var selectedVectors = new ArrayList<float[]>(selected.size());

    while (selected.size() < k && !remaining.isEmpty()) {
      var bestIndex = 0;
      var bestScore = Double.NEGATIVE_INFINITY;
      for (var i = 0; i < remaining.size(); i++) {
        var candidate = remaining.get(i);
        var vector = vectors.apply(candidate.id()).orElse(null);
        var penalty = vector == null ? 0.0 : maxSimilarity(vector, selectedVectors);
        var score = lambda * relevance.get(candidate.id()) - (1.0 - lambda) * penalty;
        if (score > bestScore) {
          bestScore = score;
          bestIndex = i;
        }
      }
      var chosen = remaining.remove(bestIndex);
      selected.add(chosen);
      vectors.apply(chosen.id()).ifPresent(selectedVectors::add);
    }
    return List.copyOf(selected);
  }

  /**
   * Relevance in {@code [0, 1]} derived from rank: the first candidate scores 1, the last 0, and a
   * sole candidate scores 1. Depending on position rather than score makes the result identical for
   * any ranking with the same order, whatever scale produced it.
   */
  private static Map<String, Double> relevanceByPosition(List<ScoredId> ranked) {
    var relevance = new HashMap<String, Double>(ranked.size());
    var last = ranked.size() - 1;
    for (var i = 0; i < ranked.size(); i++) {
      relevance.put(ranked.get(i).id(), last == 0 ? 1.0 : 1.0 - ((double) i / last));
    }
    return relevance;
  }

  /** The closest the candidate comes to anything already selected; zero when nothing is. */
  private static double maxSimilarity(float[] candidate, List<float[]> selected) {
    var highest = 0.0;
    for (var chosen : selected) {
      highest = Math.max(highest, dot(candidate, chosen));
    }
    return highest;
  }

  /** Both vectors are unit length, so their dot product is their cosine similarity. */
  private static double dot(float[] a, float[] b) {
    var sum = 0.0;
    for (var i = 0; i < Math.min(a.length, b.length); i++) {
      sum += (double) a[i] * b[i];
    }
    return sum;
  }
}
