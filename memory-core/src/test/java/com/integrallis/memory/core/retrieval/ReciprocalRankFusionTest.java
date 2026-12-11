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
import static org.assertj.core.api.Assertions.within;

import com.integrallis.memory.api.query.ScoredId;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Specification for {@link ReciprocalRankFusion}. The property that matters: fusion is driven by
 * <em>rank</em>, never by score, because a vector similarity and a keyword relevance are on
 * incomparable scales.
 */
class ReciprocalRankFusionTest {

  private static final ReciprocalRankFusion RRF = new ReciprocalRankFusion();

  private static List<ScoredId> ranking(String... ids) {
    // Descending placeholder scores; fusion must ignore their magnitudes entirely.
    var out = new ArrayList<ScoredId>();
    for (var i = 0; i < ids.length; i++) {
      out.add(new ScoredId(ids[i], ids.length - i));
    }
    return List.copyOf(out);
  }

  private static List<String> ids(List<ScoredId> fused) {
    return fused.stream().map(ScoredId::id).toList();
  }

  // --- the defining property ------------------------------------------------

  @Test
  void fusion_dependsOnRankNotScore() {
    // Same rankings, wildly different score scales.
    var tiny = List.of(new ScoredId("a", 0.002f), new ScoredId("b", 0.001f));
    var huge = List.of(new ScoredId("a", 9_000f), new ScoredId("b", 4_000f));

    var fromTiny = RRF.fuse(List.of(tiny), 10);
    var fromHuge = RRF.fuse(List.of(huge), 10);

    assertThat(ids(fromTiny)).isEqualTo(ids(fromHuge));
    assertThat(fromTiny.getFirst().score()).isEqualTo(fromHuge.getFirst().score());
  }

  @Test
  void aRetrieverWithHugeScoresCannotDominateOneWithSmallScores() {
    var vectorLike = List.of(new ScoredId("fromVector", 0.9f));
    var keywordLike = List.of(new ScoredId("fromKeyword", 250f));

    var fused = RRF.fuse(List.of(vectorLike, keywordLike), 10);

    // Both were ranked first by their own retriever, so they tie and break on id.
    assertThat(fused).hasSize(2);
    assertThat(fused.get(0).score()).isEqualTo(fused.get(1).score());
  }

  // --- ranking --------------------------------------------------------------

  @Test
  void singleRanking_preservesOrder() {
    assertThat(ids(RRF.fuse(List.of(ranking("a", "b", "c")), 10))).containsExactly("a", "b", "c");
  }

  @Test
  void agreementReinforces_soAgreedItemsOutrankSinglyRankedOnes() {
    var byVector = ranking("agreed", "onlyVector");
    var byKeyword = ranking("agreed", "onlyKeyword");

    assertThat(ids(RRF.fuse(List.of(byVector, byKeyword), 10))).startsWith("agreed");
  }

  @Test
  void anItemRankedWellInBothBeatsAnItemRankedFirstInOnlyOne() {
    // "steady" is 2nd in both; "spiky" is 1st in one and absent from the other.
    var first = ranking("spiky", "steady");
    var second = ranking("other", "steady");

    var fused = RRF.fuse(List.of(first, second), 10);

    assertThat(ids(fused)).startsWith("steady");
  }

  @Test
  void appearingInOneRankingOnly_isStillIncluded() {
    var fused = RRF.fuse(List.of(ranking("a"), ranking("b")), 10);

    assertThat(ids(fused)).containsExactlyInAnyOrder("a", "b");
  }

  @Test
  void score_isTheSumOfReciprocalRanks() {
    // Rank 1 in two rankings, with the default smoothing constant of 60.
    var fused = RRF.fuse(List.of(ranking("a"), ranking("a")), 10);

    assertThat(fused.getFirst().score()).isCloseTo(2f / 61f, within(1e-6f));
  }

  @Test
  void smoothingConstant_dampensTheAdvantageOfTopRanks() {
    var flat = new ReciprocalRankFusion(1000);
    var sharp = new ReciprocalRankFusion(1);

    // Both rankings agree, so "a" leads "b" and there is a real gap to compare.
    var first = ranking("a", "b");
    var second = ranking("a", "b");

    // With heavy smoothing the two nearly tie; with light smoothing rank 1 dominates.
    var flatGap = gap(flat.fuse(List.of(first, second), 10));
    var sharpGap = gap(sharp.fuse(List.of(first, second), 10));

    assertThat(flatGap).isLessThan(sharpGap);
  }

  private static float gap(List<ScoredId> fused) {
    return fused.get(0).score() - fused.get(1).score();
  }

  @Test
  void twoRetrieversRankingTwoItemsOppositelyCancelExactly() {
    // A property worth knowing rather than discovering in production: with equal weights, a
    // retriever that ranks [b, a] exactly offsets one that ranks [a, b]. So an *uninformative*
    // retriever breaking a tie arbitrarily can erase a real signal from an informative one. The
    // remedy is to keep uninformative candidates out of the ranking, not to reweight fusion.
    var informative = ranking("a", "b");
    var arbitrary = ranking("b", "a");

    var fused = RRF.fuse(List.of(informative, arbitrary), 2);

    assertThat(fused.get(0).score()).isEqualTo(fused.get(1).score());
    assertThat(ids(fused)).containsExactly("a", "b"); // decided by identifier, not by evidence
  }

  // --- determinism ----------------------------------------------------------

  @Test
  void ties_breakOnIdentifierSoResultsAreReproducible() {
    var fused = RRF.fuse(List.of(ranking("b", "a")), 10);
    var reversed = RRF.fuse(List.of(ranking("b", "a")), 10);

    assertThat(ids(fused)).isEqualTo(ids(reversed));

    // Two items at identical rank across symmetric rankings tie, and sort by id.
    var symmetric = RRF.fuse(List.of(ranking("b", "a"), ranking("a", "b")), 10);
    assertThat(ids(symmetric)).containsExactly("a", "b");
  }

  // --- limits and edges -----------------------------------------------------

  @Test
  void fuse_honoursK() {
    assertThat(RRF.fuse(List.of(ranking("a", "b", "c")), 2)).hasSize(2);
  }

  @Test
  void fuse_withNoRankingsReturnsNothing() {
    assertThat(RRF.fuse(List.of(), 10)).isEmpty();
  }

  @Test
  void fuse_withOnlyEmptyRankingsReturnsNothing() {
    assertThat(RRF.fuse(List.of(List.of(), List.of()), 10)).isEmpty();
  }

  @Test
  void fuse_ignoresDuplicateEntriesWithinOneRanking() {
    // A retriever should not return an id twice; if it does, the better rank wins.
    var withDuplicate = List.of(new ScoredId("a", 3f), new ScoredId("a", 1f));

    var fused = RRF.fuse(List.of(withDuplicate), 10);

    assertThat(fused).hasSize(1);
    assertThat(fused.getFirst().score()).isCloseTo(1f / 61f, within(1e-6f));
  }

  // --- invariants -----------------------------------------------------------

  @Test
  void construction_rejectsANonPositiveSmoothingConstant() {
    assertThatIllegalArgumentException().isThrownBy(() -> new ReciprocalRankFusion(0));
    assertThatIllegalArgumentException().isThrownBy(() -> new ReciprocalRankFusion(-1));
  }

  @Test
  void fuse_rejectsANonPositiveK() {
    assertThatIllegalArgumentException().isThrownBy(() -> RRF.fuse(List.of(ranking("a")), 0));
  }

  @Test
  void fuse_rejectsNulls() {
    assertThatNullPointerException().isThrownBy(() -> RRF.fuse(null, 10));
  }

  /**
   * #699: fused place n reads only the first n x perPlace entries of each ranking, so fusing the
   * same rankings fetched deeper leaves every place the shallower fetch could fill unchanged.
   */
  @Test
  void fuseByPlaceIsAPrefixWhateverDepthTheRankingsWereFetchedTo() {
    var semantic = new ArrayList<String>();
    var lexical = new ArrayList<String>();
    for (var i = 0; i < 200; i++) {
      semantic.add("r" + (100 + i));
      lexical.add("r" + (100 + Math.floorMod(i + 60, 200)));
    }
    var perPlace = 4;
    var deepest =
        ids(
            RRF.fuseByPlace(
                List.of(
                    ranking(semantic.toArray(String[]::new)),
                    ranking(lexical.toArray(String[]::new))),
                perPlace));
    for (var depth = perPlace; depth <= 200; depth += 7) {
      var fused =
          ids(
              RRF.fuseByPlace(
                  List.of(
                      ranking(semantic.subList(0, depth).toArray(String[]::new)),
                      ranking(lexical.subList(0, depth).toArray(String[]::new))),
                  perPlace));
      var reliable = depth / perPlace;
      assertThat(fused.subList(0, reliable))
          .as("depth %d", depth)
          .isEqualTo(deepest.subList(0, reliable));
    }
    // Plain fusion at two depths disagrees on the first place: the fixture exercises the defect.
    assertThat(
            ids(
                RRF.fuse(
                    List.of(
                        ranking(semantic.subList(0, 40).toArray(String[]::new)),
                        ranking(lexical.subList(0, 40).toArray(String[]::new))),
                    1)))
        .isNotEqualTo(
            ids(
                RRF.fuse(
                    List.of(
                        ranking(semantic.subList(0, 80).toArray(String[]::new)),
                        ranking(lexical.subList(0, 80).toArray(String[]::new))),
                    1)));
  }

  /** With no ranking longer than perPlace, place-by-place fusion is exactly {@link #RRF}'s. */
  @Test
  void fuseByPlaceEqualsFuseWhenEveryRankingFitsTheFirstPlace() {
    var a = ranking("x", "y", "z");
    var b = ranking("z", "w", "x");
    assertThat(ids(RRF.fuseByPlace(List.of(a, b), 3))).isEqualTo(ids(RRF.fuse(List.of(a, b), 10)));
  }
}
