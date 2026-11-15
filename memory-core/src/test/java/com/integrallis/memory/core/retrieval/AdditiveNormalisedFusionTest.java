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
package com.integrallis.memory.core.retrieval;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.query.ScoredId;
import java.util.List;
import org.junit.jupiter.api.Test;

/** #71: specification for {@link AdditiveNormalisedFusion}. */
class AdditiveNormalisedFusionTest {

  private static final AdditiveNormalisedFusion FUSION = new AdditiveNormalisedFusion();

  @Test
  void singleListIsIdentity() {
    var ranking = List.of(s("a", 3.0f), s("b", 2.0f), s("c", 1.0f));
    var fused = FUSION.fuse(List.of(ranking), 10);
    assertThat(fused).extracting(ScoredId::id).containsExactly("a", "b", "c");
    // Normalised: a=1.0, b=0.5, c=0.0
    assertThat(fused.get(0).score()).isEqualTo(1.0f);
    assertThat(fused.get(1).score()).isEqualTo(0.5f);
    assertThat(fused.get(2).score()).isEqualTo(0.0f);
  }

  @Test
  void twoListsAgreeOnTop() {
    var semantic = List.of(s("a", 0.9f), s("b", 0.7f), s("c", 0.5f));
    var lexical = List.of(s("b", 0.8f), s("a", 0.6f), s("d", 0.4f));
    var fused = FUSION.fuse(List.of(semantic, lexical), 10);
    // a: semantic=1.0, lexical=0.5  -> 1.5
    // b: semantic=0.5, lexical=1.0 -> 1.5
    // c: semantic=0.0, lexical=0.0 -> 0.0
    // d: semantic=0.0, lexical=0.0 -> 0.0 (omitted from semantic)
    assertThat(fused).extracting(ScoredId::id).containsExactly("a", "b", "c", "d");
    // a and b tied on score; tie-break on id
    assertThat(fused.get(0).id()).isEqualTo("a");
    assertThat(fused.get(1).id()).isEqualTo("b");
  }

  @Test
  void kTruncatesTheResult() {
    var ranking = List.of(s("a", 3.0f), s("b", 2.0f), s("c", 1.0f));
    var fused = FUSION.fuse(List.of(ranking), 2);
    assertThat(fused).hasSize(2);
  }

  @Test
  void emptyRankingIsIgnored() {
    var ranking = List.of(s("a", 1.0f));
    var fused = FUSION.fuse(List.of(ranking, List.of()), 10);
    assertThat(fused).extracting(ScoredId::id).containsExactly("a");
  }

  @Test
  void allEmptyRankingsYieldEmpty() {
    assertThat(FUSION.fuse(List.of(List.of(), List.of()), 10)).isEmpty();
  }

  @Test
  void repeatedIdInOneListUsesBestScoreOnly() {
    var ranking = List.of(s("a", 3.0f), s("a", 2.0f), s("b", 1.0f));
    var fused = FUSION.fuse(List.of(ranking), 10);
    // a normalised from best score 3.0 -> 1.0; b from 1.0 -> 0.0
    assertThat(fused.get(0).id()).isEqualTo("a");
    assertThat(fused.get(0).score()).isEqualTo(1.0f);
    assertThat(fused.get(1).id()).isEqualTo("b");
    assertThat(fused.get(1).score()).isEqualTo(0.0f);
  }

  @Test
  void singleItemListGetsFullScore() {
    var ranking = List.of(s("a", 42.0f));
    var fused = FUSION.fuse(List.of(ranking), 10);
    assertThat(fused.get(0).score()).isEqualTo(1.0f);
  }

  @Test
  void uniformScoresAllGetOne() {
    var ranking = List.of(s("a", 5.0f), s("b", 5.0f), s("c", 5.0f));
    var fused = FUSION.fuse(List.of(ranking), 10);
    assertThat(fused).extracting(ScoredId::score).allMatch(s -> s == 1.0f);
  }

  @Test
  void negativeScoresNormaliseCorrectly() {
    var ranking = List.of(s("a", -1.0f), s("b", 0.0f), s("c", 1.0f));
    var fused = FUSION.fuse(List.of(ranking), 10);
    // range = 2.0; a = 0.0, b = 0.5, c = 1.0
    assertThat(fused.get(0).score()).isEqualTo(1.0f); // c
    assertThat(fused.get(1).score()).isEqualTo(0.5f); // b
    assertThat(fused.get(2).score()).isEqualTo(0.0f); // a
  }

  @Test
  void nullRankingsThrows() {
    assertThatThrownBy(() -> FUSION.fuse(null, 1))
        .isInstanceOf(NullPointerException.class)
        .hasMessageContaining("rankings");
  }

  @Test
  void nonPositiveKThrows() {
    assertThatIllegalArgumentException().isThrownBy(() -> FUSION.fuse(List.of(), 0));
    assertThatIllegalArgumentException().isThrownBy(() -> FUSION.fuse(List.of(), -1));
  }

  @Test
  void rankMonotonicityHolds() {
    // Higher raw score should never produce lower normalised score within one list.
    var ranking = List.of(s("a", 3.0f), s("b", 2.0f), s("c", 1.0f));
    var fused = FUSION.fuse(List.of(ranking), 10);
    assertThat(fused.get(0).score()).isGreaterThan(fused.get(1).score());
    assertThat(fused.get(1).score()).isGreaterThan(fused.get(2).score());
  }

  @Test
  void scoreNormalisationBoundsAreZeroAndOne() {
    var r1 = List.of(s("x", 10.0f), s("y", 5.0f), s("z", 0.0f));
    var r2 = List.of(s("x", -2.0f), s("y", -1.0f), s("z", 0.0f));
    var fused = FUSION.fuse(List.of(r1, r2), 10);
    for (var s : fused) {
      assertThat(s.score()).isGreaterThanOrEqualTo(0.0f);
      // Maximum possible is 2.0 (1.0 from each of two lists), so <= 2.0
      assertThat(s.score()).isLessThanOrEqualTo(2.0f);
    }
  }

  private static ScoredId s(String id, float score) {
    return new ScoredId(id, score);
  }
}
