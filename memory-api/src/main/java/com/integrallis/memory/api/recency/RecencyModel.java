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
package com.integrallis.memory.api.recency;

import com.integrallis.memory.api.temporal.HalfLifeDecay;
import java.time.Instant;
import java.util.Objects;

/**
 * Dual-decay recency scoring for retrieval re-ranking.
 *
 * <p>Recency combines two exponential decays — <b>freshness</b> on age since creation (a longer
 * half-life) and <b>novelty</b> on age since last access (a shorter half-life) — weighted by {@code
 * freshnessWeight} (novelty takes the complement). The final ranking blends recency with semantic
 * similarity: {@code semanticWeight·similarity + (1 − semanticWeight)·recency}.
 *
 * <p>Times are supplied explicitly (including {@code now}) so scoring is deterministic and
 * testable; nothing reads a wall clock. See the Python agent-memory-server reference's recency
 * scoring (refactor-plan §6.3).
 *
 * @param freshness decay applied to age since creation
 * @param novelty decay applied to age since last access
 * @param freshnessWeight weight on freshness in {@code [0, 1]}; novelty gets {@code 1 − weight}
 */
public record RecencyModel(HalfLifeDecay freshness, HalfLifeDecay novelty, double freshnessWeight) {

  public RecencyModel {
    Objects.requireNonNull(freshness, "freshness");
    Objects.requireNonNull(novelty, "novelty");
    requireUnitInterval(freshnessWeight, "freshnessWeight");
  }

  /** The published defaults: 30-day freshness, 7-day novelty, equal weight. */
  public static RecencyModel defaults() {
    return new RecencyModel(HalfLifeDecay.ofDays(30), HalfLifeDecay.ofDays(7), 0.5);
  }

  /**
   * The recency score in {@code [0, 1]} for a memory created and last accessed at the given times.
   */
  public double recency(Instant createdAt, Instant lastAccessedAt, Instant now) {
    double f = freshness.between(createdAt, now);
    double n = novelty.between(lastAccessedAt, now);
    return freshnessWeight * f + (1.0 - freshnessWeight) * n;
  }

  /**
   * Blends a semantic similarity with a recency score.
   *
   * @param semanticWeight weight on similarity in {@code [0, 1]}; recency gets {@code 1 − weight}
   */
  public double blend(double similarity, double recency, double semanticWeight) {
    requireUnitInterval(semanticWeight, "semanticWeight");
    return semanticWeight * similarity + (1.0 - semanticWeight) * recency;
  }

  /** Convenience: compute recency from the timestamps and blend it with {@code similarity}. */
  public double score(
      double similarity,
      double semanticWeight,
      Instant createdAt,
      Instant lastAccessedAt,
      Instant now) {
    return blend(similarity, recency(createdAt, lastAccessedAt, now), semanticWeight);
  }

  private static void requireUnitInterval(double value, String name) {
    if (!(value >= 0.0 && value <= 1.0)) { // also rejects NaN
      throw new IllegalArgumentException(name + " must be in [0, 1]: " + value);
    }
  }
}
