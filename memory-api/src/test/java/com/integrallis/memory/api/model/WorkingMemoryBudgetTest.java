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
package com.integrallis.memory.api.model;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import org.junit.jupiter.api.Test;

/**
 * A session's budget has one answer (class 2, scale and unit): {@link
 * WorkingMemory#needsSummarization()} and {@link WorkingMemory#isOverBudget()} ask the same
 * question of the same transcript, so they must agree on it, as must the two token estimates.
 */
class WorkingMemoryBudgetTest {

  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final MemoryScope SESSION = MemoryScope.of("acme", "jordan").withSession("s1");

  @Test
  void aTranscriptOneCharacterOverTheBudgetIsOverBudgetByBothMeasures() {
    // 8000 tokens at four characters each is 32,000 characters; one more is over.
    var memory =
        WorkingMemory.create(SESSION, T0)
            .withMaxTokens(8000)
            .append(MemoryMessage.user("x".repeat(32_001), T0));

    assertThat(memory.tokenEstimate()).isEqualTo(memory.estimatedTokens());
    assertThat(memory.needsSummarization()).isEqualTo(memory.isOverBudget());
  }

  @Test
  void aLongSummaryCountsTheSameInBothMeasures() {
    var memory =
        WorkingMemory.create(SESSION, T0).withMaxTokens(8000).withSummary("s".repeat(40_000));

    assertThat(memory.needsSummarization()).isEqualTo(memory.isOverBudget());
  }
}
