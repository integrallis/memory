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
package com.integrallis.memory.store.vectors;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.temporal.InvalidationClaim;
import com.integrallis.memory.api.temporal.InvalidationReason;
import com.integrallis.memory.core.MemoryStore;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import org.junit.jupiter.api.Test;

/**
 * What the per-record claim limit (#503) bounds the vectors {@code _claims} column to, as a byte
 * count rather than a timing: the worst case is a record whose every claim is retroactive (recorded
 * after, and closing before, every claim recorded earlier), because the column then keeps every one
 * of them ({@link MemoryFilters#claims}). Each kept claim is {@code <at>@<recordedAt>} in 13-digit
 * epoch millis, 27 bytes, joined by {@code ;} after the 2-byte version prefix.
 */
class ClaimsColumnAtTheLimitTest {

  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");

  private static ArrayList<InvalidationClaim> retroactive(int count) {
    var claims = new ArrayList<InvalidationClaim>();
    for (var n = 0; n < count; n++) {
      claims.add(
          InvalidationClaim.of(
              T0.plus(Duration.ofDays(30)).minus(Duration.ofHours(n)),
              InvalidationReason.RETRACTED,
              "jordan",
              T0.plus(Duration.ofDays(31 + n))));
    }
    return claims;
  }

  @Test
  void atTheDefaultLimitTheColumnIsExactly1793Bytes() {
    var limit = MemoryStore.DEFAULT_MAX_CLAIMS_PER_RECORD;
    var encoded = MemoryFilters.claims(retroactive(limit));

    // Every claim is kept: the worst case, not a compacted one.
    assertThat(encoded.substring(MemoryFilters.CLAIMS_VERSION.length()).split(";")).hasSize(limit);
    var bytes = encoded.getBytes(StandardCharsets.UTF_8).length;
    assertThat(bytes).isEqualTo(2 + limit * 27 + (limit - 1)).isEqualTo(1793);
  }

  @Test
  void eachRetroactiveClaimPastTheFirstAdds28Bytes() {
    var one = MemoryFilters.claims(retroactive(1)).getBytes(StandardCharsets.UTF_8).length;
    var two = MemoryFilters.claims(retroactive(2)).getBytes(StandardCharsets.UTF_8).length;
    assertThat(one).isEqualTo(29);
    assertThat(two - one).isEqualTo(28);
  }
}
