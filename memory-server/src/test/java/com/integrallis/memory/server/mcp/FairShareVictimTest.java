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
package com.integrallis.memory.server.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Which session a newcomer takes when the server-wide bound is full (fourth review of #674): the
 * least recently used idle session of the largest holder above an equal share that has one, not
 * only of the single largest holder.
 */
class FairShareVictimTest {

  /** A session: who holds it, its order of last use, and whether a request is running on it. */
  record S(String owner, int order, boolean busy) {}

  private static List<S> sessions(String owner, int count, boolean busy, List<S> into) {
    for (var i = 0; i < count; i++) {
      into.add(new S(owner, into.size(), busy));
    }
    return into;
  }

  private static S pick(List<S> accessOrder, String newcomer, int max) {
    return McpHttpEndpoint.fairShareVictim(
        accessOrder, S::owner, s -> !s.busy(), List.of(), newcomer, max);
  }

  @Test
  void theLargestHolderWithAllSessionsBusyIsPassedOverForTheNextOneAboveTheShare() {
    var all = new ArrayList<S>();
    sessions("pinned", 16, true, all);
    for (var i = 0; i < 15; i++) {
      sessions("holder-" + i, 15, false, all);
    }
    // 16 + 225 = 241 held by 16 credentials; with the newcomer, 17 share 241 (bound 241).
    var victim = pick(all, "newcomer", all.size());
    assertThat(victim).isNotNull();
    assertThat(victim.owner()).isEqualTo("holder-0");
    assertThat(victim.order()).isEqualTo(16);
  }

  @Test
  void holdersAreRankedByCountAndTheLeastRecentlyUsedOfTheFirstIsTaken() {
    var all = new ArrayList<S>();
    sessions("small", 2, false, all);
    sessions("big", 5, false, all);
    sessions("mid", 3, false, all);
    var victim = pick(all, "newcomer", all.size());
    assertThat(victim.owner()).isEqualTo("big");
    assertThat(victim.order()).isEqualTo(2);
  }

  @Test
  void atOrBelowTheShareTheNewcomerRecyclesItsOwnAndWithNoneOfItsOwnNothingIsTaken() {
    var all = new ArrayList<S>();
    sessions("a", 2, false, all);
    sessions("b", 2, false, all);
    sessions("me", 2, false, all);
    // Three holders, the newcomer among them, share 2: nobody is above it.
    assertThat(pick(all, "me", all.size()).owner()).isEqualTo("me");

    var busyAboveShare = new ArrayList<S>();
    sessions("a", 4, true, busyAboveShare);
    sessions("b", 2, false, busyAboveShare);
    // Holders a, b and the newcomer: share 2; a is above it but busy, b is not above it.
    assertThat(pick(busyAboveShare, "newcomer", busyAboveShare.size())).isNull();
  }
}
