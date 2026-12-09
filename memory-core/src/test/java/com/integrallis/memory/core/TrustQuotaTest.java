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
package com.integrallis.memory.core;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.provenance.Trust;
import com.integrallis.memory.core.retrieval.TrustQuota;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * #390: Bounded-occupancy trust quota. Caps the fraction of untrusted content in retrieved results.
 * A quota of 1.0 disables the filter; 0.0 blocks all untrusted content.
 */
class TrustQuotaTest {

  private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");
  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");

  private MemoryRecord trusted(String id, String content) {
    return MemoryRecord.create(id, SCOPE, MemoryType.SEMANTIC, content, Map.of(), T0);
  }

  private MemoryRecord untrusted(String id, String content) {
    return MemoryRecord.create(
        id,
        SCOPE,
        MemoryType.SEMANTIC,
        content,
        Map.of(Trust.TRUST_KEY, Trust.UNTRUSTED.name()),
        T0);
  }

  @Test
  void quotaDisabled_returnsAsIs() {
    var candidates = List.of(trusted("m1", "alpha"), untrusted("m2", "beta"));
    var result = TrustQuota.apply(candidates, 2, 1.0);
    assertThat(result).containsExactlyElementsOf(candidates);
  }

  @Test
  void quotaZero_removesAllUntrusted() {
    var candidates =
        List.of(
            untrusted("m1", "alpha"),
            untrusted("m2", "beta"),
            trusted("m3", "gamma"),
            untrusted("m4", "delta"));
    var result = TrustQuota.apply(candidates, 4, 0.0);
    assertThat(result).containsExactly(trusted("m3", "gamma"));
  }

  @Test
  void quotaHalf_excessUntrustedDropped_trustedBackfills() {
    // 6 untrusted + 4 trusted in top-10; quota=0.5 → at most 5 untrusted.
    // Result: 5 untrusted + 5 trusted = 10 total.
    var candidates =
        List.of(
            untrusted("m1", "u1"),
            untrusted("m2", "u2"),
            trusted("m3", "t1"),
            untrusted("m4", "u3"),
            untrusted("m5", "u4"),
            trusted("m6", "t2"),
            untrusted("m7", "u5"),
            trusted("m8", "t3"),
            untrusted("m9", "u6"),
            trusted("m10", "t4"),
            // Beyond k: trusted items to backfill slot 11
            trusted("m11", "t5"),
            trusted("m12", "t6"));
    var result = TrustQuota.apply(candidates, 10, 0.5);
    assertThat(result).hasSize(10);
    // The 6th untrusted (m9) is dropped; t5 backfills from beyond k.
    assertThat(result.stream().filter(r -> !r.id().startsWith("m")).count()).isZero();
    assertThat(result.stream().filter(r -> r.id().equals("m9")).count()).isZero(); // dropped
    assertThat(result.stream().filter(r -> r.id().equals("m11")).count()).isOne(); // backfilled
  }

  @Test
  void quotaHalf_noTrustedToBackfill_resultSmallerThanK() {
    // 6 untrusted + 4 trusted; quota=0.5 but only 4 trusted exist.
    var candidates =
        List.of(
            untrusted("m1", "u1"),
            untrusted("m2", "u2"),
            trusted("m3", "t1"),
            untrusted("m4", "u3"),
            untrusted("m5", "u4"),
            trusted("m6", "t2"),
            untrusted("m7", "u5"),
            trusted("m8", "t3"),
            untrusted("m9", "u6"),
            trusted("m10", "t4"));
    var result = TrustQuota.apply(candidates, 10, 0.5);
    // 5 untrusted kept + 4 trusted = 9 (fewer than k because no trusted available)
    assertThat(result).hasSize(9);
  }

  @Test
  void emptyList_returnsEmpty() {
    assertThat(TrustQuota.apply(List.of(), 5, 0.5)).isEmpty();
  }

  @Test
  void preservesRankOrder_withinEachClass() {
    var candidates =
        List.of(
            trusted("m1", "first"),
            untrusted("m2", "u-first"),
            trusted("m3", "second"),
            untrusted("m4", "u-second"),
            trusted("m5", "third"));
    var result = TrustQuota.apply(candidates, 5, 0.5);
    // m1 first, m2 skipped (maxUntrusted=2, but we keep m2 and skip m4 to stay at 2 untrusted)
    // Actually with k=5, maxUntrusted=2. We have 2 untrusted total, so all kept.
    assertThat(result.stream().map(MemoryRecord::id).toList())
        .containsExactly("m1", "m2", "m3", "m4", "m5");
  }

  /**
   * With too few trusted records a place can stay empty, and the untrusted record a later place
   * admits then sits earlier in the list than its place: 4 untrusted, 1 trusted, quota 0.5, k = 4
   * gives t0 (place 1), u0 (place 2), nothing at place 3, u1 (place 4). The k returned hold
   * floor(0.5 x 4) = 2 untrusted, but the first three records hold 2, over floor(0.5 x 3) = 1: the
   * per-place bound holds per place, not per prefix of the returned list (review of #691).
   */
  @Test
  void tooFewTrustedRecords_aPrefixCanExceedThePerPlaceBound() {
    var candidates =
        List.of(
            untrusted("u0", "u0"),
            untrusted("u1", "u1"),
            untrusted("u2", "u2"),
            untrusted("u3", "u3"),
            trusted("t0", "t0"));
    var result = TrustQuota.apply(candidates, 4, 0.5);
    assertThat(result.stream().map(MemoryRecord::id)).containsExactly("t0", "u0", "u1");
    assertThat(result.stream().filter(r -> r.id().startsWith("u")).count())
        .as("the k-level cap: floor(0.5 x 4)")
        .isEqualTo(2);
    assertThat(result.subList(0, 3).stream().filter(r -> r.id().startsWith("u")).count())
        .as("a three-record prefix holds more than floor(0.5 x 3) = 1")
        .isEqualTo(2);
  }

  @Test
  void singleUntrusted_droppedWhenQuotaZero() {
    var candidates = List.of(untrusted("m1", "poison"));
    var result = TrustQuota.apply(candidates, 1, 0.0);
    assertThat(result).isEmpty();
  }
}
