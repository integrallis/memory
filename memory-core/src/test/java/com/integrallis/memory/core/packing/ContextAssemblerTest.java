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
import com.integrallis.memory.api.packing.ContextPacker;
import com.integrallis.memory.api.packing.PackingResult;
import com.integrallis.memory.api.packing.PackingStrategy;
import com.integrallis.memory.api.text.CharactersPerTokenEstimator;
import com.integrallis.memory.api.text.TokenEstimator;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * #73: the hard budget on recalled context is enforced in the library. An injection that would
 * exceed it is truncated by the declared rule (the tail is dropped), and the result names what was
 * dropped, so truncation is never silent.
 */
class ContextAssemblerTest {

  private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");
  private static final MemoryScope S = MemoryScope.of("acme", "jordan");

  private static MemoryRecord rec(String id, String content) {
    return MemoryRecord.create(id, S, MemoryType.SEMANTIC, content, Map.of(), T0);
  }

  private static final List<MemoryRecord> RANKED =
      List.of(
          rec("m1", "Jordan likes jazz."),
          rec("m2", "Jordan lives in Portland."),
          rec("m3", "Jordan has a cat named Mochi."));

  @Test
  void equalIdsInDifferentSegmentsRemainDifferentMemories() {
    var personal = rec("same", "Personal decision.");
    var team =
        MemoryRecord.create(
            "same",
            MemoryScope.of("acme", "team"),
            MemoryType.SEMANTIC,
            "Team decision.",
            Map.of(),
            T0);
    for (var strategy : PackingStrategy.values()) {
      for (int budget : new int[] {0, 1000}) {
        var packed =
            ContextAssembler.builder()
                .strategy(strategy)
                .budgetTokens(budget)
                .build()
                .assemble(List.of(personal, team), "");
        assertThat(packed.included())
            .as("%s, budget %s", strategy, budget)
            .containsExactly(personal, team);
        assertThat(packed.dropped()).isEmpty();
        assertThat(packed.text()).contains("Personal decision.", "Team decision.");
      }
    }
  }

  @Test
  void choosingTheTeamCopyDoesNotSubstituteThePersonalMemoryOrHideItsDrop() {
    var personal = rec("same", "Personal decision.");
    var team =
        MemoryRecord.create(
            "same",
            MemoryScope.of("acme", "team"),
            MemoryType.SEMANTIC,
            "Team decision.",
            Map.of(),
            T0);
    ContextPacker teamOnly =
        (ranked, estimator, budget) ->
            new PackingResult(
                List.of(ranked.get(1).withContent("untrusted replacement")), 0, budget, false);
    for (var strategy : PackingStrategy.values()) {
      var packed =
          ContextAssembler.builder()
              .strategy(strategy)
              .budgetTokens(1000)
              .packer(teamOnly)
              .build()
              .assemble(List.of(personal, team), "");
      assertThat(packed.included()).as("%s", strategy).containsExactly(team);
      assertThat(packed.dropped()).containsExactly(personal);
      assertThat(packed.text())
          .contains("Team decision.")
          .doesNotContain("Personal decision.", "untrusted replacement");
    }
  }

  @Test
  void aPackerCannotSelectAnUnknownSegmentWithAKnownId() {
    var personal = rec("same", "Personal decision.");
    ContextPacker foreign =
        (ranked, estimator, budget) ->
            new PackingResult(
                List.of(
                    MemoryRecord.create(
                        "same",
                        MemoryScope.of("elsewhere", "team"),
                        MemoryType.SEMANTIC,
                        "Unlisted memory.",
                        Map.of(),
                        T0)),
                0,
                budget,
                false);
    var packed =
        ContextAssembler.builder()
            .budgetTokens(1000)
            .packer(foreign)
            .build()
            .assemble(List.of(personal), "");
    assertThat(packed.included()).isEmpty();
    assertThat(packed.text()).isEmpty();
    assertThat(packed.dropped()).containsExactly(personal);
  }

  @Test
  void overBudgetDropsTheTailAndNamesWhatItDropped() {
    // One token per character, so the arithmetic is exact: two memories with the header,
    // separators and footer measure 95; a third would add 32.
    TokenEstimator perChar = String::length;
    var assembler =
        ContextAssembler.builder().header("Recalled:").estimator(perChar).budgetTokens(100).build();

    var packed = assembler.assemble(RANKED, "");

    assertThat(packed.strategy()).isEqualTo(PackingStrategy.GREEDY);
    assertThat(packed.budgetTokens()).isEqualTo(100);
    assertThat(packed.tokensUsed()).isEqualTo(95);
    assertThat(packed.included().stream().map(MemoryRecord::id)).containsExactly("m1", "m2");
    assertThat(packed.dropped().stream().map(MemoryRecord::id)).containsExactly("m3");
    assertThat(packed.truncated()).isTrue();
    assertThat(packed.text())
        .isEqualTo(
            "Recalled:\n- Jordan likes jazz.\n- Jordan lives in Portland."
                + "\n[context: 95/100 tokens, 2 memories]")
        .hasSize(95);
  }

  @Test
  void theCeilingHoldsUnderTheDefaultEstimatorAndIsDeterministic() {
    var estimator = new CharactersPerTokenEstimator();
    var assembler = ContextAssembler.builder().header("Recalled:").budgetTokens(20).build();

    var first = assembler.assemble(RANKED, "");
    var second = assembler.assemble(RANKED, "");

    assertThat(first).isEqualTo(second);
    // The header, the first memory and the footer measure 17 tokens; the second memory makes 24.
    assertThat(first.included().stream().map(MemoryRecord::id)).containsExactly("m1");
    assertThat(first.dropped().stream().map(MemoryRecord::id)).containsExactly("m2", "m3");
    assertThat(first.tokensUsed()).isEqualTo(estimator.estimateTokens(first.text())).isEqualTo(17);
  }

  @Test
  void aBudgetTheOverheadAloneFillsInjectsNothingAndDropsEverything() {
    TokenEstimator tenEach = text -> 10;
    var assembler =
        ContextAssembler.builder().header("Recalled:").estimator(tenEach).budgetTokens(10).build();

    var packed = assembler.assemble(RANKED, "");

    assertThat(packed.text()).isEmpty();
    assertThat(packed.included()).isEmpty();
    assertThat(packed.dropped()).hasSize(3);
    assertThat(packed.tokensUsed()).isZero();
  }

  @Test
  void noBudgetKeepsEverythingWithoutAFooter() {
    var assembler = ContextAssembler.builder().header("Recalled:").build();

    var packed = assembler.assemble(RANKED, "");

    assertThat(packed.budgetTokens()).isZero();
    assertThat(packed.dropped()).isEmpty();
    assertThat(packed.truncated()).isFalse();
    assertThat(packed.text())
        .isEqualTo(
            "Recalled:\n- Jordan likes jazz.\n- Jordan lives in Portland."
                + "\n- Jordan has a cat named Mochi.");
  }

  @Test
  void theProfileCountsAgainstTheSameBudget() {
    TokenEstimator perChar = String::length;
    var assembler =
        ContextAssembler.builder()
            .header("Recalled:")
            .profileHeader("Profile:")
            .estimator(perChar)
            .budgetTokens(100)
            .build();

    var packed = assembler.assemble(RANKED, "Jordan is a drummer.");

    // Without the profile two memories fit in 100 (95, above); with it, one (98).
    assertThat(packed.included().stream().map(MemoryRecord::id)).containsExactly("m1");
    assertThat(packed.text())
        .isEqualTo(
            "Profile:\nJordan is a drummer.\n\nRecalled:\n- Jordan likes jazz."
                + "\n[context: 98/100 tokens, 1 memories]");
  }

  /**
   * A packer that answers with equal copies of what it chose, not the instances it was given: a
   * packer may rebuild records (deserialise, re-wrap) and still mean the same memories.
   */
  static final class CopyingPacker implements ContextPacker {
    @Override
    public PackingResult pack(List<MemoryRecord> ranked, TokenEstimator estimator, int budget) {
      var chosen = new GreedyContextPacker().pack(ranked, estimator, budget);
      var copies = chosen.records().stream().map(r -> r.withContent(r.content())).toList();
      return new PackingResult(copies, chosen.tokensUsed(), chosen.budgetTokens(), chosen.exact());
    }
  }

  @Test
  void aPackerThatAnswersWithCopiesStillHasItsChoiceInjected() {
    TokenEstimator tenEach = text -> 10;
    for (var strategy : PackingStrategy.values()) {
      var packed =
          ContextAssembler.builder()
              .header("Recalled:")
              .estimator(tenEach)
              .budgetTokens(strategy == PackingStrategy.INDEX ? 40 : 30)
              .strategy(strategy)
              .packer(new CopyingPacker())
              .build()
              .assemble(RANKED, "");

      assertThat(packed.included().stream().map(MemoryRecord::id))
          .as(strategy + ": the copies' memories are injected")
          .containsExactly("m1", "m2");
      assertThat(packed.dropped().stream().map(MemoryRecord::id)).containsExactly("m3");
      assertThat(packed.text()).contains("Jordan likes jazz.", "Jordan lives in Portland.");
    }
  }
}
