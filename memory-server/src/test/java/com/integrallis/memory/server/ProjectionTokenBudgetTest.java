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
package com.integrallis.memory.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class ProjectionTokenBudgetTest {
  @Test
  void disabledBudgetDoesNotResolveOrOpenAnyModel() {
    var policy = MemoryServerConfig.projectionPolicy(0, 0, "intentionally-not-a-model");
    assertThat(policy.isCapped()).isFalse();
    assertThat(policy.tokenBudget()).isEmpty();
  }

  @Test
  void invalidBudgetsFailBeforeModelResolution() {
    assertThatThrownBy(() -> MemoryServerConfig.projectionPolicy(1, -1, "bad"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("index-max-tokens");
    assertThatThrownBy(() -> MemoryServerConfig.projectionPolicy(1, 100, " "))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("index-tokenizer");
    assertThatThrownBy(() -> MemoryServerConfig.projectionPolicy(-1, 100, "bad"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("index-max-entries");
  }
}
