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
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import com.integrallis.memory.bench.DerivativeKeySweep.Derivative;
import com.integrallis.memory.bench.DerivativeKeySweep.Entry;
import com.integrallis.memory.bench.DerivativeKeySweep.Haystack;
import com.integrallis.memory.bench.DerivativeKeySweep.Unit;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.ToIntFunction;
import org.junit.jupiter.api.Test;

/**
 * Each arm builds what it claims to build, and the budget cut serves, dedupes and credits gold the
 * way the C3/C5 protocol states. Every arm must differ observably from {@code raw}, or a comparison
 * against it measures nothing.
 */
class DerivativeKeySweepTest {

  /** One token per character, so budgets in a test read as lengths. */
  private static final ToIntFunction<String> CHARS = String::length;

  private static Haystack haystack() {
    return new Haystack(
        "h",
        List.of(
            new Unit("t1", "aaaa", null), new Unit("t2", "bbbb", null), new Unit("t3", "cc", null)),
        Map.of(
            "fact",
            List.of(
                new Derivative("f1", "x", List.of("t1"), null),
                new Derivative("f2", "yy", List.of("t2", "t3"), null))),
        List.of());
  }

  private static List<String> keys(List<Entry> entries) {
    return entries.stream().map(Entry::key).toList();
  }

  @Test
  void armsBuildTheirRecords() {
    var h = haystack();
    assertThat(keys(DerivativeKeySweep.entries("raw", h))).containsExactly("aaaa", "bbbb", "cc");
    assertThat(keys(DerivativeKeySweep.entries("only:fact", h))).containsExactly("x", "yy");
    assertThat(keys(DerivativeKeySweep.entries("fused:fact", h)))
        .containsExactly("aaaa", "bbbb", "cc", "x", "yy");
    assertThat(keys(DerivativeKeySweep.entries("merge:fact", h)))
        .containsExactly("x aaaa", "yy bbbb", "yy cc");

    var expand = DerivativeKeySweep.entries("expand:fact", h);
    assertThat(keys(expand)).containsExactly("aaaa", "bbbb", "cc", "x", "yy");
    var f2 = expand.get(4);
    assertThat(f2.served()).extracting(DerivativeKeySweep.Served::id).containsExactly("t2", "t3");
    assertThat(f2.served())
        .extracting(DerivativeKeySweep.Served::text)
        .containsExactly("bbbb", "cc");

    // A derivative served as itself is credited with the turns it cites, never with itself.
    var only = DerivativeKeySweep.entries("only:fact", h);
    assertThat(only.get(1).served().getFirst().covers()).containsExactlyInAnyOrder("t2", "t3");
  }

  @Test
  void unknownArmsAndFamiliesAreRefused() {
    assertThatIllegalArgumentException()
        .isThrownBy(() -> DerivativeKeySweep.entries("only:summary", haystack()));
    assertThatIllegalArgumentException()
        .isThrownBy(() -> DerivativeKeySweep.entries("raw:fact", haystack()));
    assertThatIllegalArgumentException()
        .isThrownBy(() -> DerivativeKeySweep.entries("replace:fact", haystack()));
  }

  @Test
  void budgetStopsAtTheFirstUnitThatOverflowsAndDedupesExpansions() {
    var expand = DerivativeKeySweep.entries("expand:fact", haystack());
    // Ranked: f2 (serves t2, t3), then t2 again (already served), then t1.
    var ranked = List.of(expand.get(4), expand.get(1), expand.get(0));
    // t2 costs 5, t3 costs 3, t1 costs 5 (one separator token each).
    var fill = DerivativeKeySweep.fill(ranked, 12, CHARS);
    assertThat(fill.served()).extracting(DerivativeKeySweep.Served::id).containsExactly("t2", "t3");
    assertThat(fill.tokens()).isEqualTo(8);
    assertThat(fill.exhausted()).isFalse();
    assertThat(fill.covered()).containsExactly("t2", "t3");

    var all = DerivativeKeySweep.fill(ranked, 100, CHARS);
    assertThat(all.served())
        .extracting(DerivativeKeySweep.Served::id)
        .containsExactly("t2", "t3", "t1");
    assertThat(all.exhausted()).isTrue();

    // Strict prefix: a unit that does not fit stops the fill, nothing after it is tried.
    assertThat(DerivativeKeySweep.fill(ranked, 4, CHARS).served()).isEmpty();
  }

  @Test
  void topKAndReciprocalRankCreditGoldThroughCitations() {
    var only = DerivativeKeySweep.entries("only:fact", haystack());
    var ranked = List.of(only.get(0), only.get(1));
    assertThat(DerivativeKeySweep.reciprocalRank(ranked, Set.of("t3"), 10)).isEqualTo(0.5);
    assertThat(DerivativeKeySweep.reciprocalRank(ranked, Set.of("t3"), 1)).isZero();
    var top = DerivativeKeySweep.top(ranked, 1, CHARS);
    assertThat(top.covered()).containsExactly("t1");
    assertThat(top.tokens()).isEqualTo(2);
  }

  @Test
  void containmentUsesLocomoNormalisationOnWordBoundaries() {
    assertThat(DerivativeKeySweep.normalize("The Caroline, said: \"7 May 2023!\""))
        .isEqualTo("caroline said 7 may 2023");
    var text = DerivativeKeySweep.normalize("Melanie went to the beach on 7 May, 2023.");
    assertThat(DerivativeKeySweep.contains(text, List.of("7 May 2023"))).isTrue();
    assertThat(DerivativeKeySweep.contains(text, List.of("May 20"))).isFalse();
    assertThat(DerivativeKeySweep.contains(text, List.of("the"))).isFalse();
  }
}
