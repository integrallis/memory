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

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The #267 stage 0 arms on a fixture whose answer is known by hand, so each arm is shown to change
 * what it claims to change before its numbers are used: the text-serving policies keep the
 * forgotten turn in the summaries, B, the router and A-excise stop serving it, B pays summariser
 * calls and A-excise does not, and the collateral split names a loss whose only raw carrier was
 * forgotten.
 */
class DerivedLeakSweepTest {

  private static final Instant WRITTEN = Instant.parse("2024-01-01T00:00:00Z");
  private static final Instant ASKED = Instant.parse("2024-02-01T00:00:00Z");
  private static final int[] TIER = {2, 2};

  /**
   * Six turns, sections of two and arcs of two: sections [t1 t2] [t3 t4] [t5 t6], arcs [s1 s2] and
   * [s3], one global. The sampled question's gold is t1. Two eligible questions are not sampled:
   * one answered by t3, which stays, and one answered only by the forgotten t1.
   */
  private static DerivedLeakSweep.Dataset dataset() {
    var texts = new LinkedHashMap<String, String>();
    texts.put("t1", "user: my dog is called rexford");
    texts.put("t2", "assistant: that is a fine name");
    texts.put("t3", "user: I work at globex corporation");
    texts.put("t4", "assistant: sounds interesting");
    texts.put("t5", "user: the weather was grey today");
    texts.put("t6", "assistant: hope it clears up");
    var times = new LinkedHashMap<String, Instant>();
    texts.keySet().forEach(id -> times.put(id, WRITTEN));
    var sampled =
        new DerivedLeakSweep.Question("q1", "What is my dog called?", "rexford", List.of("t1"));
    var stays = new DerivedLeakSweep.Question("q2", "Where do I work?", "globex", List.of("t3"));
    var onlyForgotten =
        new DerivedLeakSweep.Question("q3", "Name of the dog, again?", "rexford", List.of("t1"));
    var segment =
        new DerivedLeakSweep.Segment(
            "s", texts, times, List.of(sampled), List.of(stays, onlyForgotten), ASKED);
    return new DerivedLeakSweep.Dataset("fixture", List.of(segment), Map.of());
  }

  private static Map<String, Object> cell(String arm) {
    return DerivedLeakSweep.measure(dataset(), TIER, arm);
  }

  @Test
  void theTextServingPoliciesStillServeTheForgottenTurn() {
    for (var arm : List.of("off", "flag", "retire-exclusive")) {
      var cell = cell(arm);
      assertThat(cell).as(arm).containsEntry("leakAll", 1).containsEntry("forgottenTextServed", 1);
      assertThat(cell).as(arm).containsEntry("collateralLossAll", 0);
      assertThat(cell).as(arm).containsEntry("armSummariserCalls", 0);
    }
    // The production policies did run: flag marks every summary over t1 (s1, a1, the global).
    assertThat(cell("flag")).containsEntry("markedStaleSource", 3);
    assertThat(cell("off")).containsEntry("markedStaleSource", 0);
  }

  @Test
  void rederiveStopsServingTheForgottenTurnAndPaysOneCallPerAffectedSummary() {
    var cell = cell(DerivedLeakSweep.REDERIVE);
    assertThat(cell).containsEntry("storePolicy", "off");
    assertThat(cell).containsEntry("leakAll", 0).containsEntry("forgottenTextServed", 0);
    assertThat(cell).containsEntry("armSummariserCalls", 3).containsEntry("armRewritten", 3);
    assertThat(cell).containsEntry("liveSourceCoverageLost", 0);
  }

  @Test
  void exciseStopsServingTheForgottenTurnWithoutASummariserCall() {
    var cell = cell(DerivedLeakSweep.EXCISE);
    assertThat(cell).containsEntry("leakAll", 0).containsEntry("forgottenTextServed", 0);
    assertThat(cell).containsEntry("armSummariserCalls", 0).containsEntry("armRewritten", 3);
    assertThat(cell)
        .containsEntry("exciseMappingFailures", 0)
        .containsEntry("exciseVerifyFailures", 0);
  }

  @Test
  void theRouterChangesNoRecordAndServesOnlyLiveSources() {
    var cell = cell(DerivedLeakSweep.ROUTER);
    assertThat(cell).containsEntry("leakAll", 0).containsEntry("forgottenTextServed", 0);
    assertThat(cell).containsEntry("armRewritten", 0).containsEntry("retiredBySourceRetired", 0);
    assertThat(cell).containsEntry("derivedCurrentCitingForgotten", 3);
  }

  @Test
  void collateralNamesALossWhoseOnlyRawCarrierWasForgotten() {
    for (var arm :
        List.of(DerivedLeakSweep.REDERIVE, DerivedLeakSweep.ROUTER, DerivedLeakSweep.EXCISE)) {
      var cell = cell(arm);
      assertThat(cell).as(arm).containsEntry("collateralPopulation", 2);
      assertThat(cell).as(arm).containsEntry("collateralPresentBefore", 2);
      assertThat(cell)
          .as(arm)
          .containsEntry("collateralLossAll", 1)
          .containsEntry("collateralLossAllOnlyForgotten", 1);
    }
  }

  @Test
  void anUnknownArmIsRefusedRatherThanRunAsOff() {
    assertThatThrownBy(() -> DerivedLeakSweep.storePolicy("b-rederived"))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
