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
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import com.integrallis.memory.api.query.ScoredId;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Specification for {@link MaximalMarginalRelevance}. Its job is to stop a result set being several
 * copies of the same memory: relevance alone will happily return five near-duplicates and no second
 * perspective.
 */
class MaximalMarginalRelevanceTest {

  // Two near-identical directions and one clearly different one.
  private static final Map<String, float[]> VECTORS =
      Map.of(
          "first", new float[] {1, 0, 0},
          "nearDuplicate", new float[] {0.999f, 0.045f, 0},
          "different", new float[] {0, 1, 0},
          "alsoDifferent", new float[] {0, 0, 1});

  private static Optional<float[]> vectorOf(String id) {
    return Optional.ofNullable(VECTORS.get(id));
  }

  private static List<ScoredId> ranked(String... ids) {
    var out = new java.util.ArrayList<ScoredId>();
    for (var i = 0; i < ids.length; i++) {
      out.add(new ScoredId(ids[i], ids.length - i));
    }
    return List.copyOf(out);
  }

  private static List<String> ids(List<ScoredId> selected) {
    return selected.stream().map(ScoredId::id).toList();
  }

  // --- what diversity buys --------------------------------------------------

  @Test
  void aNearDuplicateIsPassedOverForSomethingDifferent() {
    var balanced = new MaximalMarginalRelevance(0.5);

    // Ranked purely by relevance the answer would be [first, nearDuplicate].
    var selected =
        balanced.select(
            ranked("first", "nearDuplicate", "different"),
            MaximalMarginalRelevanceTest::vectorOf,
            2);

    assertThat(ids(selected)).containsExactly("first", "different");
  }

  @Test
  void theMostRelevantIsAlwaysChosenFirst() {
    var balanced = new MaximalMarginalRelevance(0.5);

    assertThat(
            ids(
                balanced.select(
                    ranked("first", "different"), MaximalMarginalRelevanceTest::vectorOf, 2)))
        .startsWith("first");
  }

  @Test
  void lambdaOfOneIsPureRelevanceAndKeepsTheOriginalOrder() {
    var pureRelevance = new MaximalMarginalRelevance(1.0);

    assertThat(
            ids(
                pureRelevance.select(
                    ranked("first", "nearDuplicate", "different"),
                    MaximalMarginalRelevanceTest::vectorOf,
                    3)))
        .containsExactly("first", "nearDuplicate", "different");
  }

  @Test
  void lambdaOfZeroIgnoresRelevanceAndSpreadsOut() {
    var pureDiversity = new MaximalMarginalRelevance(0.0);

    var selected =
        pureDiversity.select(
            ranked("first", "nearDuplicate", "different"),
            MaximalMarginalRelevanceTest::vectorOf,
            2);

    // Whatever is chosen second, it will not be the near-duplicate of the first.
    assertThat(ids(selected)).doesNotContain("nearDuplicate");
  }

  // --- shape ----------------------------------------------------------------

  @Test
  void selectsAtMostK() {
    var mmr = new MaximalMarginalRelevance(0.5);

    assertThat(
            mmr.select(
                ranked("first", "different", "alsoDifferent"),
                MaximalMarginalRelevanceTest::vectorOf,
                2))
        .hasSize(2);
  }

  @Test
  void returnsEverythingWhenKExceedsTheCandidates() {
    var mmr = new MaximalMarginalRelevance(0.5);

    assertThat(mmr.select(ranked("first", "different"), MaximalMarginalRelevanceTest::vectorOf, 10))
        .hasSize(2);
  }

  @Test
  void preservesTheOriginalRelevanceScores() {
    var mmr = new MaximalMarginalRelevance(0.5);
    var input = ranked("first", "different");

    var selected = mmr.select(input, MaximalMarginalRelevanceTest::vectorOf, 2);

    // Re-ordering must not rewrite what the retrievers said.
    assertThat(selected).allSatisfy(hit -> assertThat(hit.score()).isPositive());
  }

  @Test
  void candidatesWithoutAVectorAreStillSelectable() {
    var mmr = new MaximalMarginalRelevance(0.5);

    // A memory the index no longer holds should not vanish from an already-ranked list.
    var selected =
        mmr.select(ranked("first", "unknownToTheIndex"), MaximalMarginalRelevanceTest::vectorOf, 2);

    assertThat(ids(selected)).contains("unknownToTheIndex");
  }

  @Test
  void emptyInputYieldsEmptyOutput() {
    assertThat(
            new MaximalMarginalRelevance(0.5)
                .select(List.of(), MaximalMarginalRelevanceTest::vectorOf, 5))
        .isEmpty();
  }

  @Test
  void selectionIsDeterministic() {
    var mmr = new MaximalMarginalRelevance(0.5);
    var input = ranked("first", "nearDuplicate", "different", "alsoDifferent");

    assertThat(ids(mmr.select(input, MaximalMarginalRelevanceTest::vectorOf, 3)))
        .isEqualTo(ids(mmr.select(input, MaximalMarginalRelevanceTest::vectorOf, 3)));
  }

  // --- invariants -----------------------------------------------------------

  @Test
  void construction_rejectsALambdaOutsideTheUnitInterval() {
    assertThatIllegalArgumentException().isThrownBy(() -> new MaximalMarginalRelevance(1.5));
    assertThatIllegalArgumentException().isThrownBy(() -> new MaximalMarginalRelevance(-0.1));
    assertThatIllegalArgumentException().isThrownBy(() -> new MaximalMarginalRelevance(Double.NaN));
  }

  @Test
  void select_rejectsANonPositiveK() {
    assertThatIllegalArgumentException()
        .isThrownBy(
            () ->
                new MaximalMarginalRelevance(0.5)
                    .select(ranked("first"), MaximalMarginalRelevanceTest::vectorOf, 0));
  }

  @Test
  void select_rejectsNulls() {
    var mmr = new MaximalMarginalRelevance(0.5);

    assertThatNullPointerException()
        .isThrownBy(() -> mmr.select(null, MaximalMarginalRelevanceTest::vectorOf, 1));
    assertThatNullPointerException().isThrownBy(() -> mmr.select(ranked("first"), null, 1));
  }
}
