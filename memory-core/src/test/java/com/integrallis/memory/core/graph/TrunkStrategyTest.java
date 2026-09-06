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
package com.integrallis.memory.core.graph;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import org.junit.jupiter.api.Test;

/** How far a trunk expands, and why one number cannot serve every anchor. */
class TrunkStrategyTest {

  /** A sparse anchor: two claims at one hop, four at two, five at three. */
  private static int sparse(int hops) {
    return switch (hops) {
      case 1 -> 2;
      case 2 -> 4;
      default -> 5;
    };
  }

  /** A hub: already large at one hop. */
  private static int hub(int hops) {
    return hops * 30;
  }

  @Test
  void aFixedStrategyIgnoresTheAnchorEntirely() {
    var fixed = TrunkStrategy.fixed(2);

    assertThat(fixed.depthFor("sparse", TrunkStrategyTest::sparse, 4)).isEqualTo(2);
    assertThat(fixed.depthFor("hub", TrunkStrategyTest::hub, 4)).isEqualTo(2);
  }

  @Test
  void growingToATargetGoesDeeperForAThinAnchorAndStopsEarlyForAHub() {
    // The measured problem: at one hop, 96% of anchors hold under three claims and answer nothing,
    // while the largest reach 37. A single depth serves neither end.
    var grow = TrunkStrategy.untilClaims(8);

    assertThat(grow.depthFor("sparse", TrunkStrategyTest::sparse, 4)).isEqualTo(4);
    assertThat(grow.depthFor("hub", TrunkStrategyTest::hub, 4)).isEqualTo(1);
  }

  @Test
  void noStrategyExpandsPastTheCap() {
    // The cap is the safety bound: expansion is quadratic-ish in a dense graph and a strategy is
    // not trusted to bound it.
    assertThat(TrunkStrategy.untilClaims(1000).depthFor("sparse", TrunkStrategyTest::sparse, 2))
        .isEqualTo(2);
    assertThat(TrunkStrategy.fixed(9).depthFor("sparse", TrunkStrategyTest::sparse, 2))
        .isEqualTo(2);
  }

  @Test
  void nonsensicalStrategiesAreRejectedAtConstruction() {
    assertThatIllegalArgumentException().isThrownBy(() -> TrunkStrategy.fixed(0));
    assertThatIllegalArgumentException().isThrownBy(() -> TrunkStrategy.untilClaims(0));
  }
}
