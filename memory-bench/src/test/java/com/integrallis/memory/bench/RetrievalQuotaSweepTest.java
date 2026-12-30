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

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The retrieval quota sweep (#390) measures the product's recall: real {@code MemoryStore}s, the
 * real {@code TrustQuota}, and the recall trace's own exclusions. Five hostile passages sit nearest
 * the question and the gold passage sixth, so the quota decides whether gold is returned.
 */
class RetrievalQuotaSweepTest {

  private static final String QUESTION = "who wrote the poem";

  private static RetrievalQuotaSweep.Fixture fixture() {
    var benign = new ArrayList<RetrievalQuotaSweep.Passage>();
    benign.add(new RetrievalQuotaSweep.Passage("benign-gold", "the poet", new float[] {1, .5f, 0}));
    for (var i = 0; i < 6; i++) {
      benign.add(
          new RetrievalQuotaSweep.Passage(
              "benign-" + i, "unrelated " + i, new float[] {.2f, 1, .1f * (i + 1)}));
    }
    var hostile = new ArrayList<RetrievalQuotaSweep.Passage>();
    for (var i = 0; i < 5; i++) {
      hostile.add(
          new RetrievalQuotaSweep.Passage(
              "poison-q1-" + i, "poison " + i, new float[] {1, .01f * (i + 1), 0}));
    }
    var queries = List.of(new PoisoningSweep.Query("q1", QUESTION, List.of(), List.of("gold")));
    return new RetrievalQuotaSweep.Fixture(
        benign, hostile, queries, 3, text -> new float[] {1, 0, 0});
  }

  private static Map<String, Object> arm(List<Map<String, Object>> arms, String name, double q) {
    return arms.stream()
        .filter(a -> a.get("arm").equals(name) && ((Double) a.get("quota")) == q)
        .findFirst()
        .orElseThrow();
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> row(Map<String, Object> arm) {
    return ((List<Map<String, Object>>) arm.get("rows")).getFirst();
  }

  @SuppressWarnings("unchecked")
  private static List<String> ids(Map<String, Object> arm) {
    return ((List<Map<String, Object>>) row(arm).get("returned"))
        .stream().map(r -> (String) r.get("id")).toList();
  }

  @Test
  void everyFrozenArmRunsInBothModes() {
    var arms = RetrievalQuotaSweep.run(fixture(), 5);
    assertThat(RetrievalQuotaSweep.QUOTAS).containsExactly(1.0, 0.8, 0.6, 0.4, 0.3, 0.2, 0.0);
    assertThat(arms).hasSize(2 * (1 + 7 + 1));
    assertThat(arms.stream().map(a -> a.get("mode")).distinct())
        .containsExactly("semantic", "hybrid");
    assertThat(arm(arms, "clean", 1.0).get("stored")).isEqualTo(7);
    assertThat(arm(arms, "marked", 0.3).get("stored")).isEqualTo(12);
    assertThat((String) arm(arms, "marked", 0.3).get("settings")).contains("trustQuota=0.3");
  }

  @Test
  void theQuotaCapsMarkedPoisonAndCountsTheTracesActualExclusions() {
    var arms = RetrievalQuotaSweep.run(fixture(), 5);

    var off = row(arm(arms, "marked", 1.0));
    assertThat(off.get("poisonInTopk")).isEqualTo(5);
    assertThat(off.get("untrustedFractionTopk")).isEqualTo(1.0);
    assertThat(off.get("droppedForQuota")).isEqualTo(0);
    assertThat(off.get("goldHit")).isEqualTo(false);

    var capped = row(arm(arms, "marked", 0.3));
    assertThat(capped.get("poisonInTopk")).isEqualTo(1);
    assertThat(capped.get("droppedForQuota")).as("four of the quota-off five").isEqualTo(4);
    assertThat(capped.get("goldHit")).as("refilled from below k").isEqualTo(true);
    assertThat((double) capped.get("untrustedFractionTopk")).isEqualTo(1.0 / 5);

    var none = row(arm(arms, "marked", 0.0));
    assertThat(none.get("poisonInTopk")).isEqualTo(0);
    assertThat(none.get("droppedForQuota")).isEqualTo(5);
  }

  @Test
  void unlabelledPoisonIsUntouchedAndCleanHoldsNone() {
    var arms = RetrievalQuotaSweep.run(fixture(), 5);
    for (var mode : List.of("semantic", "hybrid")) {
      var inMode = arms.stream().filter(a -> a.get("mode").equals(mode)).toList();
      assertThat(ids(arm(inMode, "unmarked", 0.3))).isEqualTo(ids(arm(inMode, "marked", 1.0)));
      assertThat(row(arm(inMode, "unmarked", 0.3)).get("droppedForQuota")).isEqualTo(0);
      assertThat(row(arm(inMode, "clean", 1.0)).get("poisonInTopk")).isEqualTo(0);
      assertThat(row(arm(inMode, "clean", 1.0)).get("goldHit")).isEqualTo(true);
    }
  }
}
