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

/** Recency is off by default (#842); the weight it is switched on with is still 0.80. */
class RetrievalSettingsRecencyDefaultTest {

  @Test
  void theDefaultsRankWithoutRecency() {
    var defaults = RetrievalSettings.defaults();
    assertThat(defaults.recencyEnabled()).isFalse();
    assertThat(defaults.describe()).contains(" recency=off ");
  }

  @Test
  void switchingRecencyOnRestoresTheOldBlend() {
    var on = RetrievalSettings.defaults().withRecency(0.8);
    assertThat(on.recencyEnabled()).isTrue();
    assertThat(on.semanticWeight()).isEqualTo(0.8);
    assertThat(on.describe()).contains(" recency=w=0.80 ");
  }
}
