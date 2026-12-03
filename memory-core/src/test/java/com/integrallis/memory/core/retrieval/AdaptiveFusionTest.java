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

import com.integrallis.memory.api.query.ScoredId;
import java.util.List;
import org.junit.jupiter.api.Test;

/** #12: adaptive fusion weights channels by their rank-1 / rank-2 score separation. */
class AdaptiveFusionTest {

  private final AdaptiveFusion fusion = new AdaptiveFusion();

  @Test
  void emptyRankingsYieldEmptyResult() {
    assertThat(fusion.fuse(List.of(), 5)).isEmpty();
  }

  @Test
  void singleRankingIsReturnedUnchanged() {
    var r = List.of(sid("a", 1.0f), sid("b", 0.5f), sid("c", 0.2f));
    var fused = fusion.fuse(List.of(r), 5);
    assertThat(fused).extracting(ScoredId::id).containsExactly("a", "b", "c");
  }

  @Test
  void degenerateChannelGetsZeroWeight() {
    // Channel 1: flat scores — all equal → weight 0
    var flat = List.of(sid("a", 0.5f), sid("b", 0.5f), sid("c", 0.5f));
    // Channel 2: discriminating — a clearly stands out
    var discriminating = List.of(sid("a", 1.0f), sid("b", 0.3f), sid("c", 0.1f));

    var fused = fusion.fuse(List.of(flat, discriminating), 3);

    // Because channel 1 has weight 0, the ordering should be exactly channel 2's ordering.
    assertThat(fused).extracting(ScoredId::id).containsExactly("a", "b", "c");
  }

  @Test
  void bothChannelsAgreeYieldsEqualWeights() {
    var r1 = List.of(sid("a", 1.0f), sid("b", 0.5f));
    var r2 = List.of(sid("a", 10.0f), sid("b", 5.0f));

    var fused = fusion.fuse(List.of(r1, r2), 3);

    // Both channels have the same relative separation (top - second = half the range),
    // so both get equal weight. Both rank a above b, so a wins.
    assertThat(fused).extracting(ScoredId::id).startsWith("a");
  }

  @Test
  void candidateNotInDegenerateChannelStillWinsFromDiscriminatingOne() {
    var flat = List.of(sid("x", 0.5f), sid("y", 0.5f));
    var discriminating = List.of(sid("a", 1.0f), sid("b", 0.2f));

    var fused = fusion.fuse(List.of(flat, discriminating), 4);

    // flat channel has weight 0 (all scores equal), so x and y accrue no score: the
    // discriminating channel's winner leads. They are still candidates (PR #451 review: a zero
    // weight ranks a channel last, it never removes what it found), tied at 0 with b, the
    // discriminating channel's minimum, and ordered by id.
    assertThat(fused).extracting(ScoredId::id).containsExactly("a", "b", "x", "y");
  }

  @Test
  void kLimitsResultSize() {
    var r = List.of(sid("a", 1.0f), sid("b", 0.5f), sid("c", 0.2f));
    assertThat(fusion.fuse(List.of(r), 2)).hasSize(2);
  }

  private static ScoredId sid(String id, float score) {
    return new ScoredId(id, score);
  }
}
