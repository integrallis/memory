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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.inference.Intent;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.packing.BudgetSlices;
import com.integrallis.memory.api.text.TokenEstimator;
import java.io.StringReader;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ContextSlicesTest {
  private static final TokenEstimator CHARS = String::length;
  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");

  private static MemoryRecord record(String id, String type, int chars) {
    return MemoryRecord.create(id, SCOPE, type, "x".repeat(chars), Map.of(), Instant.EPOCH);
  }

  private static BudgetSlices policy(String general, String temporal, String overflow) {
    return BudgetSlices.read(
        new StringReader(
            """
        version=fixture-v1
        fallback=history
        types.semantic=facts
        types.source=evidence
        types.episodic=history
        types.turn=recent-turns
        shares.GENERAL=%s
        shares.TEMPORAL=%s
        overflow=%s
        """
                .formatted(general, temporal, overflow)));
  }

  private static ContextAssembler assembler(BudgetSlices policy, int ceiling) {
    return ContextAssembler.builder()
        .header("")
        .budgetTokens(ceiling)
        .estimator(CHARS)
        .slices(policy)
        .build();
  }

  @Test
  void everyNamedSliceCanBeEnabledAloneAndIsObservable() {
    var names = List.of("facts", "evidence", "history", "recent-turns");
    var types = List.of("semantic", "source", "episodic", "turn");
    var records =
        java.util.stream.IntStream.range(0, 4)
            .mapToObj(i -> record("m" + i, types.get(i), 10))
            .toList();
    for (var n = 0; n < names.size(); n++) {
      var shares = names.get(n) + ":1000";
      var result =
          assembler(policy(shares, shares, "facts,evidence,history,recent-turns"), 200)
              .assemble(records, "", Intent.GENERAL, "");
      assertThat(result.included()).containsExactly(records.get(n));
      assertThat(result.allocation().orElseThrow().slices().get(names.get(n)).enabled()).isTrue();
      assertThat(
              result.allocation().orElseThrow().slices().values().stream()
                  .filter(slice -> slice.enabled())
                  .count())
          .isEqualTo(1);
    }
  }

  @Test
  void oneEnabledSlicePreservesTheExistingPrefixFillRule() {
    var candidates =
        List.of(
            record("first", "semantic", 90),
            record("boundary", "semantic", 90),
            record("tail", "semantic", 10));
    var policy = policy("facts:1000", "facts:1000", "facts,evidence,history,recent-turns");
    var baseline =
        ContextAssembler.builder()
            .header("")
            .budgetTokens(160)
            .estimator(CHARS)
            .build()
            .assemble(candidates, "");
    var sliced = assembler(policy, 160).assemble(candidates, "", Intent.GENERAL, "");
    assertThat(sliced.included()).containsExactlyElementsOf(baseline.included());
    assertThat(sliced.text()).isEqualTo(baseline.text());
  }

  @Test
  void overflowRecoveryDoesNotReverseTheOriginalRelevanceOrder() {
    var high = record("high", "semantic", 200);
    var low = record("low", "semantic", 100);
    var policy =
        policy(
            "facts:400,history:600",
            "facts:400,history:600",
            "facts,history,evidence,recent-turns");
    var result = assembler(policy, 400).assemble(List.of(high, low), "", Intent.GENERAL, "");
    assertThat(result.included()).containsExactly(high, low);
  }

  @Test
  void finalCombinedTextIsMeasuredWhenTokenCountsAreNotAdditive() {
    var policy = policy("facts:1000", "facts:1000", "facts,evidence,history,recent-turns");
    TokenEstimator nonAdditive =
        text -> text.length() + (text.contains("QUESTION\n\n") && text.contains("\n- ") ? 200 : 0);
    var packed =
        ContextAssembler.builder()
            .header("")
            .budgetTokens(150)
            .estimator(nonAdditive)
            .slices(policy)
            .build()
            .assemble(List.of(record("f", "semantic", 20)), "", Intent.GENERAL, "QUESTION");
    assertThat(packed.text()).isEmpty();
    assertThat(packed.dropped()).hasSize(1);
  }

  @Test
  void intentChangesSelectionAndReportsItsBindingSlice() {
    var history = record("h", "episodic", 120);
    var fact = record("f", "semantic", 120);
    var policy =
        policy(
            "facts:1000,history:0", "facts:0,history:1000", "history,facts,evidence,recent-turns");
    var assembler = assembler(policy, 200);
    var general = assembler.assemble(List.of(history, fact), "", Intent.GENERAL, "question");
    var temporal = assembler.assemble(List.of(history, fact), "", Intent.TEMPORAL, "question");
    assertThat(general.included()).containsExactly(fact);
    assertThat(temporal.included()).containsExactly(history);
    assertThat(general.allocation().orElseThrow().version()).isEqualTo("fixture-v1");
    assertThat(general.allocation().orElseThrow().slices().get("history").enabled()).isFalse();
    assertThat(general.tokensUsed() + "question".length() + 2).isLessThanOrEqualTo(200);
  }

  @Test
  void unusedSharesFlowInTheConfiguredOrderAndKeepRankWithinEachSlice() {
    var h1 = record("h1", "episodic", 80);
    var h2 = record("h2", "episodic", 80);
    var f1 = record("f1", "semantic", 80);
    var candidates = List.of(h1, h2, f1);
    var factFirst =
        policy(
            "facts:250,history:250,evidence:500",
            "facts:250,history:250,evidence:500",
            "facts,history,evidence,recent-turns");
    var historyFirst =
        policy(
            "facts:250,history:250,evidence:500",
            "facts:250,history:250,evidence:500",
            "history,facts,evidence,recent-turns");
    assertThat(assembler(factFirst, 150).assemble(candidates, "", Intent.GENERAL, "").included())
        .containsExactly(f1);
    assertThat(assembler(historyFirst, 150).assemble(candidates, "", Intent.GENERAL, "").included())
        .containsExactly(h1);
  }

  @Test
  void fixedQuestionIsChargedBeforeAnySliceAndNeverTruncated() {
    var policy = policy("facts:1000", "facts:1000", "facts,evidence,history,recent-turns");
    var assembler = assembler(policy, 80);
    assertThatThrownBy(
            () ->
                assembler.assemble(
                    List.of(record("f", "semantic", 1)), "", Intent.GENERAL, "q".repeat(81)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("fixed");
    var packed =
        assembler.assemble(
            List.of(record("f", "semantic", 20)), "", Intent.GENERAL, "q".repeat(79));
    assertThat(packed.included()).isEmpty();
    assertThat(packed.text()).isEmpty();
  }

  @Test
  void policyRejectsUnknownKeysAndInvalidSharesRatherThanSilentlyIgnoringThem() {
    assertThatThrownBy(
            () -> policy("facts:999", "facts:1000", "facts,evidence,history,recent-turns"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> policy("facts:1000", "facts:1000", "facts,facts,history,recent-turns"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () ->
                BudgetSlices.read(
                    new StringReader("version=v1\nshares.GENERAL=facts:1000\noverfow=facts\n")))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void equalIdsInDifferentSegmentsRemainDistinctWithSlicing() {
    var first = record("same", "semantic", 10);
    var second =
        MemoryRecord.create(
            "same", MemoryScope.of("acme", "team"), "semantic", "other", Map.of(), Instant.EPOCH);
    var policy = policy("facts:1000", "facts:1000", "facts,evidence,history,recent-turns");
    assertThat(
            assembler(policy, 200)
                .assemble(List.of(first, second), "", Intent.GENERAL, "")
                .included())
        .containsExactly(first, second);
  }
}
