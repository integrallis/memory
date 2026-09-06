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

import java.util.function.IntUnaryOperator;

/**
 * How far a trunk expands from its anchor.
 *
 * <p>A single fixed depth is wrong for the same reason it was wrong on the query side: the right
 * depth varies, and here it varies by anchor. Measured 2026-09-06 over exactly-parsed
 * FactConsolidation claims — at one hop, <b>96% of anchors hold fewer than three claims</b> and the
 * trunk is useless; at three hops the median is 4-8 claims but the largest reaches 37. One number
 * cannot serve both ends of that distribution.
 *
 * <p><b>The honest limit of anything implemented here.</b> A trunk is built at write time, when no
 * query exists. Measured on the same data: growing until a trunk holds eight claims beats a fixed
 * three hops on multi-hop questions (0.76 against 0.69) and <em>over-expands</em> single-hop ones —
 * identical recall for 54% more claims. Nothing decidable at build time separates those two cases,
 * because the thing that separates them is the question. Any build-time strategy, rule or model, is
 * a guess about queries that have not arrived.
 *
 * <p>That is precisely where a <b>learned</b> strategy belongs and why one is not shipped here. A
 * classifier needs a label — "the depth this anchor should have had" — and at cold start there is
 * none. A deployment with a query log has exactly that signal: replay the log, score each anchor's
 * trunk at each depth, and learn the mapping for <em>this</em> corpus's question distribution. So
 * this is an interface with two deterministic implementations and a documented third slot, rather
 * than a classifier trained on nothing.
 *
 * <p>The complementary answer is to stop guessing: build shallow trunks and let the query-time walk
 * expand from them, since {@link ClaimGraph#depthFor} does know the question. That composition is
 * untested and is the obvious next experiment.
 */
@FunctionalInterface
public interface TrunkStrategy {

  /**
   * The hop depth to expand this anchor to.
   *
   * @param anchor the entity the trunk is built around
   * @param claimsWithin how many claims lie within a given number of hops — the only structural
   *     signal available before a query exists, and cheap because the caller already walks
   * @param maxHops never expand past this
   * @return the depth to use, at least 1 and never above {@code maxHops}
   */
  int depthFor(String anchor, IntUnaryOperator claimsWithin, int maxHops);

  /**
   * A fixed depth for every anchor — the current behaviour, and the ablation baseline.
   *
   * <p>Kept as the default. It is the weakest strategy measured but it is predictable, costs no
   * extra traversal, and is what every existing number was produced under.
   */
  static TrunkStrategy fixed(int hops) {
    if (hops < 1) {
      throw new IllegalArgumentException("hops must be positive: " + hops);
    }
    return (anchor, claimsWithin, maxHops) -> Math.min(hops, maxHops);
  }

  /**
   * Deepen until the trunk holds {@code target} claims, then stop.
   *
   * <p>Targets the measured failure directly: a trunk with two claims answers nothing, whatever its
   * depth. Measured better than a fixed three hops on multi-hop questions and worse on single-hop,
   * for the reason in the class note — so this is offered, not defaulted.
   *
   * @param target how many claims make a trunk worth retrieving
   */
  static TrunkStrategy untilClaims(int target) {
    if (target < 1) {
      throw new IllegalArgumentException("target must be positive: " + target);
    }
    return (anchor, claimsWithin, maxHops) -> {
      for (var hops = 1; hops < maxHops; hops++) {
        if (claimsWithin.applyAsInt(hops) >= target) {
          return hops;
        }
      }
      return maxHops;
    };
  }
}
