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

import com.integrallis.memory.api.query.Fusion;
import com.integrallis.memory.api.query.ScoredId;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/**
 * An invariant every fusion must keep (PR #451 review): fusion orders candidates, it never removes
 * them. The fused set is the union of the input rankings, truncated to k; a channel weighted to
 * zero ranks its candidates last, it does not delete them.
 */
class FusionKeepsEveryCandidateTest {

  static final Map<String, Fusion> FUSIONS =
      Map.of(
          "rrf", new ReciprocalRankFusion(1),
          "additive", new AdditiveNormalisedFusion(),
          "adaptive", new AdaptiveFusion());

  static final List<List<List<ScoredId>>> INPUTS =
      List.of(
          // distinct winners
          List.of(
              List.of(new ScoredId("a", 0.9f), new ScoredId("b", 0.5f)),
              List.of(new ScoredId("c", 3f), new ScoredId("a", 1f))),
          // lexical top two tie: adaptive weight 0 for that channel
          List.of(
              List.of(new ScoredId("a", 0.9f), new ScoredId("b", 0.5f)),
              List.of(new ScoredId("c", 2f), new ScoredId("d", 2f))),
          // semantic top two tie (duplicates)
          List.of(
              List.of(
                  new ScoredId("d1", 0.95f), new ScoredId("d2", 0.95f), new ScoredId("e", 0.4f)),
              List.of(new ScoredId("f", 3f), new ScoredId("g", 1f))),
          // every channel flat: all weights 0
          List.of(
              List.of(new ScoredId("a", 0.5f), new ScoredId("b", 0.5f)),
              List.of(new ScoredId("c", 1f), new ScoredId("d", 1f))),
          // three channels, one single-item
          List.of(
              List.of(new ScoredId("a", 0.8f), new ScoredId("b", 0.2f)),
              List.of(new ScoredId("c", 5f)),
              List.of(new ScoredId("b", 2f), new ScoredId("e", 2f))));

  @Test
  void theFusedSetIsTheUnionTruncatedToK() {
    FUSIONS.forEach(
        (name, fusion) -> {
          for (var input : INPUTS) {
            var union = new LinkedHashSet<String>();
            input.forEach(r -> r.forEach(s -> union.add(s.id())));
            for (var k = 1; k <= union.size() + 1; k++) {
              var fused = fusion.fuse(input, k).stream().map(ScoredId::id).toList();
              assertThat(fused)
                  .as("%s, k=%d, %s", name, k, input)
                  .hasSize(Math.min(k, union.size()))
                  .doesNotHaveDuplicates();
              assertThat(union).as("%s, k=%d", name, k).containsAll(fused);
              if (k >= union.size()) {
                assertThat(fused.stream().collect(Collectors.toSet()))
                    .as("%s, k=%d, %s", name, k, input)
                    .isEqualTo(union);
              }
            }
          }
        });
  }
}
