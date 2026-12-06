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
package com.integrallis.memory.core.packing;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.packing.PackingStrategy;
import com.integrallis.memory.api.text.CharactersPerTokenEstimator;
import com.integrallis.memory.api.text.TokenEstimator;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * The budget is exact (#73, owner decision 2026-12-06): the rendered context, separators and footer
 * included, measured by the same estimator, never exceeds the budget, and the reported {@code
 * tokensUsed} is that measured count.
 */
class ContextAssemblerExactBudgetTest {

  private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");
  private static final MemoryScope S = MemoryScope.of("acme", "jordan");

  private static MemoryRecord rec(String id, String content) {
    return MemoryRecord.create(id, S, MemoryType.SEMANTIC, content, Map.of(), T0);
  }

  private static final List<MemoryRecord> RANKED =
      List.of(
          rec("a", "Jordan likes jazz."),
          rec("b", "Jordan lives in Portland."),
          rec(
              "c",
              "Release checklist for the payments service\nStep one: freeze the branch. Step two:"
                  + " run the migration dry run. Step three: page the on-call engineer."),
          rec("d", "Jordan has a cat named Mochi."),
          rec("e", "Office wifi password rotation\nThe guest password rotates monthly."));

  private static final List<Integer> BUDGETS =
      List.of(1, 5, 20, 40, 60, 61, 62, 63, 64, 70, 80, 90, 100, 120, 150, 200, 1000);

  private static final List<TokenEstimator> ESTIMATORS =
      List.of(
          new CharactersPerTokenEstimator(), new CharactersPerTokenEstimator(1), String::length);

  @ParameterizedTest
  @EnumSource(PackingStrategy.class)
  void theRenderedContextNeverExceedsTheBudgetAndReportsItsMeasuredCost(PackingStrategy strategy) {
    for (var estimator : ESTIMATORS) {
      for (var budget : BUDGETS) {
        for (var profile : List.of("", "Jordan is a drummer.")) {
          var packed =
              ContextAssembler.builder()
                  .header("Recalled:")
                  .strategy(strategy)
                  .estimator(estimator)
                  .budgetTokens(budget)
                  .build()
                  .assemble(RANKED, profile);
          var label = strategy + " budget=" + budget + " profile=" + !profile.isEmpty();
          if (packed.text().isEmpty()) {
            assertThat(packed.tokensUsed()).as(label).isZero();
            continue;
          }
          var measured = estimator.estimateTokens(packed.text());
          assertThat(measured)
              .as(label + ": measured cost of the rendered text")
              .isLessThanOrEqualTo(budget);
          assertThat(packed.tokensUsed()).as(label + ": reported tokensUsed").isEqualTo(measured);
          assertThat(packed.text()).as(label).contains("/" + budget + " tokens, ");
          assertThat(packed.text()).as(label).contains(" " + measured + "/" + budget + " tokens");
        }
      }
    }
  }

  @ParameterizedTest
  @EnumSource(PackingStrategy.class)
  void withoutABudgetTheReportedCostIsTheMeasuredCost(PackingStrategy strategy) {
    var estimator = new CharactersPerTokenEstimator();
    var packed =
        ContextAssembler.builder()
            .header("Recalled:")
            .strategy(strategy)
            .build()
            .assemble(RANKED, "");
    assertThat(packed.included()).hasSize(RANKED.size());
    assertThat(packed.tokensUsed()).isEqualTo(estimator.estimateTokens(packed.text()));
  }
}
