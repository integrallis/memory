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
package com.integrallis.memory.bench;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.query.BlendNormalisation;
import com.integrallis.memory.bench.dataset.EvalSet;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * {@code memory.bench.blendNormalisation} (#226) reaches every configuration and changes what the
 * sweep scores, so an arm run under it cannot silently be the default under another name.
 */
class DatasetSweepBlendNormalisationTest {

  private static final Instant NOW = Instant.parse("2026-06-01T00:00:00Z");

  /**
   * BlendScaleTest's fixture as one timed query: a, the relevant document, is the closer match and
   * a year old; b is weaker and new. At recency 0.7 (the recency group's {@code recency-w=0.7}) the
   * cosine gap loses to b's freshness unless only the order of the scores counts (RANK). Both are
   * returned at k=2 under every mode: the blend reorders the fused top k, it never changes the set.
   */
  private static double reciprocalRank(String configured) {
    var documents = new LinkedHashMap<String, String>();
    documents.put("a", "alpha note");
    documents.put("b", "beta note");
    var query =
        new EvalSet.Query(
            "q",
            "zzz",
            documents,
            Set.of("a"),
            Map.of("a", NOW.minus(Duration.ofDays(365)), "b", NOW),
            NOW);
    var settings =
        DatasetSweep.withBlendNormalisation(Ablations.select(new String[] {"recency"}), configured)
            .get("recency")
            .stream()
            .filter(c -> c.name().equals("recency-w=0.7"))
            .findFirst()
            .orElseThrow()
            .settings();
    return DatasetSweep.evaluate(
            2,
            List.of(query),
            Map.of("q/a", new float[] {1f, 0.1f}, "q/b", new float[] {0.6f, 0.8f}),
            Map.of("q", new float[] {1f, 0f}),
            settings,
            2,
            null,
            3)
        .mrr();
  }

  @Test
  void theArmChangesWhatTheSweepScores() {
    assertThat(reciprocalRank(null)).isEqualTo(0.5);
    assertThat(reciprocalRank("max")).isEqualTo(0.5);
    assertThat(reciprocalRank("raw")).isEqualTo(0.5);
    assertThat(reciprocalRank("rank")).isEqualTo(1.0);
  }

  @Test
  void everyCaseCarriesTheNamedNormalisationAndUnsetChangesNothing() {
    var groups = Ablations.select(new String[] {"retrievers", "recency"});

    assertThat(DatasetSweep.withBlendNormalisation(groups, null)).isSameAs(groups);
    assertThat(DatasetSweep.withBlendNormalisation(groups, " ")).isSameAs(groups);
    DatasetSweep.withBlendNormalisation(groups, "RaNk")
        .values()
        .forEach(
            cases ->
                assertThat(cases)
                    .allSatisfy(
                        c ->
                            assertThat(c.settings().blendNormalisation())
                                .isEqualTo(BlendNormalisation.RANK)));
  }

  @Test
  void anUnknownValueFails() {
    assertThatThrownBy(
            () ->
                DatasetSweep.withBlendNormalisation(
                    Ablations.select(new String[] {"retrievers"}), "minmax"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("minmax");
  }
}
