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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.within;

import com.integrallis.memory.api.temporal.HalfLifeDecay;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;

/**
 * Specification for {@link RecencyModel}, the dual-decay recency re-ranker: freshness (age since
 * creation) and novelty (age since last access) combined, then blended with semantic similarity.
 * See the Python agent-memory-server reference's recency scoring (refactor-plan §6.3).
 */
class RecencyModelTest {

  private static final Instant NOW = Instant.parse("2026-09-01T00:00:00Z");

  @Test
  void defaults_use30DayFreshnessAnd7DayNovelty() {
    var model = RecencyModel.defaults();

    assertThat(model.freshness().halfLife()).isEqualTo(Duration.ofDays(30));
    assertThat(model.novelty().halfLife()).isEqualTo(Duration.ofDays(7));
    assertThat(model.freshnessWeight()).isCloseTo(0.5, within(1e-9));
  }

  @Test
  void recency_atCreationAndAccess_isOne() {
    var model = RecencyModel.defaults();

    assertThat(model.recency(NOW, NOW, NOW)).isCloseTo(1.0, within(1e-9));
  }

  @Test
  void recency_blendsFreshnessAndNovelty() {
    var model = RecencyModel.defaults(); // 30d/7d half-lives, equal weight
    var createdAt = NOW.minus(Duration.ofDays(30)); // freshness = 0.5
    var lastAccessedAt = NOW.minus(Duration.ofDays(7)); // novelty = 0.5

    assertThat(model.recency(createdAt, lastAccessedAt, NOW)).isCloseTo(0.5, within(1e-9));
  }

  @Test
  void recency_freshnessWeightOfOne_ignoresNovelty() {
    var model = new RecencyModel(HalfLifeDecay.ofDays(30), HalfLifeDecay.ofDays(7), 1.0);
    var createdAt = NOW.minus(Duration.ofDays(30)); // freshness = 0.5
    var lastAccessedAt = NOW.minus(Duration.ofDays(70)); // novelty ~ 0, but weighted out

    assertThat(model.recency(createdAt, lastAccessedAt, NOW)).isCloseTo(0.5, within(1e-9));
  }

  @Test
  void blend_weightsSimilarityAgainstRecency() {
    var model = RecencyModel.defaults();

    // 0.7 * 0.8 + 0.3 * 0.5 = 0.71
    assertThat(model.blend(0.8, 0.5, 0.7)).isCloseTo(0.71, within(1e-9));
  }

  @Test
  void score_combinesRecencyAndBlendEndToEnd() {
    var model = RecencyModel.defaults();
    var createdAt = NOW.minus(Duration.ofDays(30)); // freshness = 0.5
    var lastAccessedAt = NOW.minus(Duration.ofDays(7)); // novelty = 0.5 -> recency 0.5

    // semanticWeight 0.7, similarity 0.8 -> 0.7*0.8 + 0.3*0.5 = 0.71
    assertThat(model.score(0.8, 0.7, createdAt, lastAccessedAt, NOW)).isCloseTo(0.71, within(1e-9));
  }

  @Test
  void construction_rejectsWeightOutsideUnitInterval() {
    assertThatIllegalArgumentException()
        .isThrownBy(() -> new RecencyModel(HalfLifeDecay.ofDays(30), HalfLifeDecay.ofDays(7), 1.5));
    assertThatIllegalArgumentException()
        .isThrownBy(
            () -> new RecencyModel(HalfLifeDecay.ofDays(30), HalfLifeDecay.ofDays(7), -0.1));
    assertThatIllegalArgumentException()
        .isThrownBy(
            () -> new RecencyModel(HalfLifeDecay.ofDays(30), HalfLifeDecay.ofDays(7), Double.NaN));
  }

  @Test
  void blend_rejectsSemanticWeightOutsideUnitInterval() {
    var model = RecencyModel.defaults();

    assertThatIllegalArgumentException().isThrownBy(() -> model.blend(0.8, 0.5, 1.2));
    assertThatIllegalArgumentException().isThrownBy(() -> model.blend(0.8, 0.5, -0.2));
  }
}
