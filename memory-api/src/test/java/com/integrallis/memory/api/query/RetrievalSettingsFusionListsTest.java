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
package com.integrallis.memory.api.query;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/**
 * The temporal window (#68) and entity boost (#71) switches: off by default, kept by every wither.
 */
class RetrievalSettingsFusionListsTest {

  @Test
  void bothAreOffByDefaultAndDescribeSaysNothingOfThem() {
    var defaults = RetrievalSettings.defaults();
    assertThat(defaults.temporalWindow()).isFalse();
    assertThat(defaults.entityBoost()).isFalse();
    assertThat(defaults.describe()).doesNotContain("temporalWindow").doesNotContain("entityBoost");
  }

  @Test
  void eachSwitchIsDescribedWhenOn() {
    var on = RetrievalSettings.defaults().withTemporalWindow(true).withEntityBoost(true);
    assertThat(on.temporalWindow()).isTrue();
    assertThat(on.entityBoost()).isTrue();
    assertThat(on.describe()).endsWith(" temporalWindow entityBoost");
    assertThat(on.withTemporalWindow(false).describe()).doesNotContain("temporalWindow");
    assertThat(on.withEntityBoost(false).describe()).doesNotContain("entityBoost");
  }

  @Test
  void everyWitherKeepsBoth() {
    var on = RetrievalSettings.defaults().withTemporalWindow(true).withEntityBoost(true);
    for (var other :
        java.util.List.of(
            on.withGraphHops(2),
            on.withNarratedExpansion(false),
            on.withOverFetch(8),
            on.withFusionType(FusionType.ADDITIVE),
            on.withFusionSmoothing(60),
            on.withoutRecency(),
            on.withRecency(0.5),
            on.withDiversity(0.5),
            on.withoutDiversity(),
            on.withSimilarityFloor(0.1f),
            on.withImportance(0.2),
            on.withDifficultyGateThreshold(0.9f),
            on.withTrustQuota(0.5),
            on.withProfileCapTokens(256),
            on.withProfileCadence(3),
            on.withSourceChannel(true),
            on.hybrid(),
            on.semanticOnly(),
            on.lexicalOnly())) {
      assertThat(other.temporalWindow()).as(other.describe()).isTrue();
      assertThat(other.entityBoost()).as(other.describe()).isTrue();
    }
  }

  @Test
  void theEighteenComponentFormLeavesBothOff() {
    var d = RetrievalSettings.defaults();
    var legacy =
        new RetrievalSettings(
            d.semanticEnabled(),
            d.lexicalEnabled(),
            d.similarityFloor(),
            d.overFetch(),
            d.fusionSmoothing(),
            d.recencyEnabled(),
            d.semanticWeight(),
            d.diversityEnabled(),
            d.diversityLambda(),
            d.importanceWeight(),
            d.graphHops(),
            d.narrateExpansion(),
            d.difficultyGateThreshold(),
            d.trustQuota(),
            d.fusionType(),
            d.profileCapTokens(),
            d.profileCadence(),
            true);
    assertThat(legacy.sourceChannel()).isTrue();
    assertThat(legacy.temporalWindow()).isFalse();
    assertThat(legacy.entityBoost()).isFalse();
  }
}
