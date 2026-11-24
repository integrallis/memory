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
 * The source channel switch (#266): off by default, visible in describe(), kept by every wither.
 */
class RetrievalSettingsSourceChannelTest {

  @Test
  void theChannelIsOffByDefaultAndAbsentFromDescribe() {
    assertThat(RetrievalSettings.defaults().sourceChannel()).isFalse();
    assertThat(RetrievalSettings.defaults().describe()).doesNotContain("source");
  }

  @Test
  void switchingItOnIsObservable() {
    var on = RetrievalSettings.defaults().withSourceChannel(true);
    assertThat(on.sourceChannel()).isTrue();
    assertThat(on.describe()).endsWith(" source");
    assertThat(on.withSourceChannel(false).describe()).doesNotContain("source");
  }

  @Test
  void everyOtherWitherKeepsTheChannel() {
    var on = RetrievalSettings.defaults().withSourceChannel(true);
    assertThat(on.withGraphHops(2).sourceChannel()).isTrue();
    assertThat(on.withOverFetch(8).sourceChannel()).isTrue();
    assertThat(on.withFusionType(FusionType.ADDITIVE).sourceChannel()).isTrue();
    assertThat(on.withoutRecency().sourceChannel()).isTrue();
    assertThat(on.withDiversity(0.5).sourceChannel()).isTrue();
    assertThat(on.withSimilarityFloor(0.1f).sourceChannel()).isTrue();
    assertThat(on.withImportance(0.2).sourceChannel()).isTrue();
    assertThat(on.withTrustQuota(0.5).sourceChannel()).isTrue();
    assertThat(on.withProfileCapTokens(256).sourceChannel()).isTrue();
    assertThat(on.hybrid().sourceChannel()).isTrue();
    assertThat(on.semanticOnly().sourceChannel()).isTrue();
  }
}
