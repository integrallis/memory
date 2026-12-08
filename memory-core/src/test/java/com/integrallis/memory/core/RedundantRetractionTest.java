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

import com.integrallis.memory.api.admission.AdmissionJournal;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.api.temporal.InvalidationClaim;
import com.integrallis.memory.api.temporal.InvalidationReason;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * #612 item 1: re-retracting a retired record is a no-op. A claim that changes no answer, because
 * the record already holds one of the same reason, cause and provenance that closes it no later and
 * was recorded no later, lands nothing: no claim, no journal line, nothing counted toward the claim
 * limit (#503). A claim that does change an answer still lands: one closing earlier (retroactive),
 * or one of another reason.
 */
class RedundantRetractionTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");

  private MemoryStore store;
  private final java.util.List<AdmissionJournal.Entry> lines = new ArrayList<>();

  @BeforeEach
  void setUp() {
    store =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(3),
            null,
            RetrievalSettings.defaults().semanticOnly());
    store.admissionJournal(AdmissionJournal.inMemory(lines));
    store.remember(
        MemoryRecord.create("r", SCOPE, "semantic", "Jordan's badge is 4471.", Map.of(), T0),
        new float[] {1, 0, 0});
  }

  @AfterEach
  void tearDown() {
    store.close();
  }

  private static InvalidationClaim retraction(Duration after) {
    var at = T0.plus(after);
    return InvalidationClaim.of(at, InvalidationReason.RETRACTED, "jordan", at);
  }

  private int claims() {
    return store.get(SCOPE, "r").orElseThrow().validity().invalidations().size();
  }

  private long retiredLines() {
    return lines.stream().filter(l -> l.outcome() == AdmissionJournal.Outcome.RETIRED).count();
  }

  @Test
  void retractingARetiredRecordAgainLandsNothing() {
    store.maxClaimsPerRecord(2);
    assertThat(store.invalidate(SCOPE, "r", retraction(Duration.ofDays(1)))).isTrue();
    for (var n = 2; n < 100; n++) {
      // A retried DELETE: the server stamps each retry later than the last.
      assertThat(store.invalidate(SCOPE, "r", retraction(Duration.ofDays(n)))).isTrue();
    }
    assertThat(claims()).isEqualTo(1);
    assertThat(retiredLines()).isEqualTo(1);
    assertThat(store.claimLimitRefusals()).isZero();
  }

  @Test
  void anotherWritersRetractionIsNotRedundant() {
    // Review of #647: the claim listing names who retracted; a second writer's claim is its own.
    var first = T0.plus(Duration.ofDays(1));
    store.invalidate(
        SCOPE, "r", InvalidationClaim.of(first, InvalidationReason.RETRACTED, "agent-w", first));
    var second = T0.plus(Duration.ofDays(2));
    store.invalidate(
        SCOPE, "r", InvalidationClaim.of(second, InvalidationReason.RETRACTED, "dana", second));
    assertThat(store.get(SCOPE, "r").orElseThrow().validity().invalidations())
        .extracting(InvalidationClaim::writerId)
        .containsExactlyInAnyOrder("agent-w", "dana");
    assertThat(retiredLines()).isEqualTo(2);
  }

  @Test
  void aClaimThatChangesAnAnswerStillLands() {
    store.invalidate(SCOPE, "r", retraction(Duration.ofDays(10)));
    // Retroactive: recorded later, closing earlier, so as known now the record closed sooner.
    store.invalidate(
        SCOPE,
        "r",
        InvalidationClaim.of(
            T0.plus(Duration.ofDays(5)),
            InvalidationReason.RETRACTED,
            "jordan",
            T0.plus(Duration.ofDays(11))));
    assertThat(claims()).isEqualTo(2);
    // Another reason is another statement about the record.
    var later = T0.plus(Duration.ofDays(12));
    store.invalidate(
        SCOPE, "r", InvalidationClaim.of(later, InvalidationReason.EXPIRED, "x", later));
    assertThat(claims()).isEqualTo(3);
    // Another provenance is another statement too.
    store.invalidate(SCOPE, "r", retraction(Duration.ofDays(13)).withProvenance("ticket-7"));
    assertThat(claims()).isEqualTo(4);
    assertThat(retiredLines()).isEqualTo(4);
  }
}
