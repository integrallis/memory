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
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.api.temporal.InvalidationClaim;
import com.integrallis.memory.api.temporal.InvalidationReason;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The per-record claim limit (#503) at the store: every path that lands a claim on a stored record
 * goes through it, so a library caller building its own retroactive claims (each recorded later and
 * closing earlier than the last, the case that grows the vectors {@code _claims} column) is refused
 * at the limit as a REST DELETE is.
 */
class ClaimLimitTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");

  private MemoryStore store;

  @BeforeEach
  void setUp() {
    store =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(3),
            null,
            RetrievalSettings.defaults().semanticOnly());
    store.remember(
        MemoryRecord.create("r", SCOPE, "semantic", "Jordan's badge is 4471.", Map.of(), T0),
        new float[] {1, 0, 0});
  }

  @AfterEach
  void tearDown() {
    store.close();
  }

  /** The {@code n}th retroactive claim: recorded a day after the last, closing an hour earlier. */
  private static InvalidationClaim retroactive(int n) {
    return InvalidationClaim.of(
        T0.plus(Duration.ofDays(30)).minus(Duration.ofHours(n)),
        InvalidationReason.RETRACTED,
        "jordan",
        T0.plus(Duration.ofDays(31 + n)));
  }

  @Test
  void theDefaultIsSixtyFourClaimsPerRecord() {
    assertThat(MemoryStore.DEFAULT_MAX_CLAIMS_PER_RECORD).isEqualTo(64);
    assertThat(store.maxClaimsPerRecord()).isEqualTo(64);
    assertThat(store.claimLimitRefusals()).isZero();
  }

  @Test
  void theClaimPastTheLimitIsRefusedCountedAndChangesNothing() {
    store.maxClaimsPerRecord(4);
    for (var n = 0; n < 4; n++) {
      assertThat(store.invalidate(SCOPE, "r", retroactive(n))).isTrue();
    }
    var before = store.get(SCOPE, "r").orElseThrow();
    assertThat(before.validity().invalidations()).hasSize(4);

    assertThatThrownBy(() -> store.invalidate(SCOPE, "r", retroactive(4)))
        .isInstanceOf(MemoryStore.ClaimLimitException.class)
        .hasMessageContaining("claim limit")
        .hasMessageContaining("4")
        .hasMessageContaining("memory.server.claims.max-per-record");
    assertThatThrownBy(() -> store.invalidate(SCOPE, "r", retroactive(5)))
        .isInstanceOf(MemoryStore.ClaimLimitException.class);

    assertThat(store.claimLimitRefusals()).isEqualTo(2);
    var after = store.get(SCOPE, "r").orElseThrow();
    assertThat(after.validity().invalidations()).isEqualTo(before.validity().invalidations());
    assertThat(after.validity().validTo()).isEqualTo(before.validity().validTo());
  }

  @Test
  void aClaimTheRecordAlreadyHoldsIsNotANewClaimAndIsNotRefused() {
    store.maxClaimsPerRecord(2);
    store.invalidate(SCOPE, "r", retroactive(0));
    store.invalidate(SCOPE, "r", retroactive(1));

    assertThat(store.invalidate(SCOPE, "r", retroactive(1))).isTrue();
    assertThat(store.claimLimitRefusals()).isZero();
  }

  @Test
  void aLimitBelowOneIsRefused() {
    assertThatIllegalArgumentException().isThrownBy(() -> store.maxClaimsPerRecord(0));
  }
}
