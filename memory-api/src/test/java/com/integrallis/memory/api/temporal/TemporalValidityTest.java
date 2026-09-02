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
package com.integrallis.memory.api.temporal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import java.time.Instant;
import org.junit.jupiter.api.Test;

/**
 * Specification for {@link TemporalValidity}, the bi-temporal validity window that lets a fact
 * carry two independent timelines: <em>valid time</em> (when it is true in the world) and
 * <em>transaction time</em> (when the system knew it). See "Zep: A Temporal Knowledge Graph
 * Architecture for Agent Memory" (arXiv 2501.13956).
 */
class TemporalValidityTest {

  private static final Instant JAN = Instant.parse("2026-01-01T00:00:00Z");
  private static final Instant MAR = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant APR = Instant.parse("2026-04-01T00:00:00Z");
  private static final Instant JUN = Instant.parse("2026-06-01T00:00:00Z");
  private static final Instant SEP = Instant.parse("2026-09-01T00:00:00Z");
  private static final Instant FAR_FUTURE = Instant.parse("3000-01-01T00:00:00Z");

  @Test
  void startingAt_isOpenEndedInBothTimelines() {
    var v = TemporalValidity.startingAt(MAR, MAR);

    assertThat(v.validFrom()).isEqualTo(MAR);
    assertThat(v.recordedAt()).isEqualTo(MAR);
    assertThat(v.isOpenValidity()).isTrue();
    assertThat(v.isCurrentRecord()).isTrue();
  }

  @Test
  void isValidAt_isHalfOpen_inclusiveStart_exclusiveEnd() {
    var v = TemporalValidity.of(MAR, JUN, MAR, Instant.MAX);

    assertThat(v.isValidAt(JAN)).isFalse(); // before the window
    assertThat(v.isValidAt(MAR)).isTrue(); // at the start, inclusive
    assertThat(v.isValidAt(APR)).isTrue(); // within
    assertThat(v.isValidAt(JUN)).isFalse(); // at the end, exclusive
    assertThat(v.isValidAt(SEP)).isFalse(); // after the window
  }

  @Test
  void openValidity_holdsIntoTheFarFuture() {
    var v = TemporalValidity.startingAt(MAR, MAR);

    assertThat(v.isValidAt(SEP)).isTrue();
    assertThat(v.isValidAt(FAR_FUTURE)).isTrue();
  }

  @Test
  void wasKnownAt_tracksTheTransactionTimeline() {
    var v =
        TemporalValidity.of(MAR, Instant.MAX, JUN, SEP); // learned in June, forgotten in September

    assertThat(v.wasKnownAt(MAR)).isFalse(); // not yet ingested
    assertThat(v.wasKnownAt(JUN)).isTrue();
    assertThat(v.wasKnownAt(SEP)).isFalse(); // no longer the current record
  }

  @Test
  void invalidate_closesTheRealWorldWindow_soTrueThenDiffersFromTrueNow() {
    var open = TemporalValidity.startingAt(MAR, MAR); // e.g. "lives in Denver", true from March
    var closed = open.invalidate(JUN); // moved away in June

    assertThat(closed.isValidAt(APR)).isTrue(); // was true in April
    assertThat(closed.isValidAt(SEP)).isFalse(); // not true now (September)
    assertThat(closed.isOpenValidity()).isFalse();
    assertThat(closed.validTo()).isEqualTo(JUN);

    assertThat(open.isValidAt(SEP)).isTrue(); // original is immutable
  }

  @Test
  void supersede_closesTheTransactionTimeline() {
    var known = TemporalValidity.startingAt(MAR, JAN);
    var superseded = known.supersede(JUN);

    assertThat(superseded.wasKnownAt(MAR)).isTrue();
    assertThat(superseded.wasKnownAt(SEP)).isFalse();
    assertThat(superseded.isCurrentRecord()).isFalse();

    assertThat(known.isCurrentRecord()).isTrue(); // original is immutable
  }

  @Test
  void holdsAt_requiresBothValidAndKnown() {
    var v = TemporalValidity.of(MAR, JUN, MAR, Instant.MAX);

    assertThat(v.holdsAt(APR, SEP)).isTrue();
    assertThat(v.holdsAt(SEP, SEP)).isFalse(); // valid window has closed
    assertThat(v.holdsAt(APR, JAN)).isFalse(); // not yet known
  }

  @Test
  void construction_rejectsInvertedValidWindow() {
    assertThatIllegalArgumentException()
        .isThrownBy(() -> TemporalValidity.of(JUN, MAR, MAR, Instant.MAX));
  }

  @Test
  void construction_rejectsInvertedTransactionWindow() {
    assertThatIllegalArgumentException().isThrownBy(() -> TemporalValidity.of(MAR, JUN, SEP, JUN));
  }

  @Test
  void construction_rejectsNulls() {
    assertThatNullPointerException()
        .isThrownBy(() -> TemporalValidity.of(null, JUN, MAR, Instant.MAX));
  }

  @Test
  void invalidate_rejectsInstantBeforeValidFrom() {
    var v = TemporalValidity.startingAt(MAR, MAR);

    assertThatIllegalArgumentException().isThrownBy(() -> v.invalidate(JAN));
  }

  @Test
  void invalidate_afterAClosedWindow_keepsTheEarliestClaim() {
    var closed = TemporalValidity.of(MAR, JUN, MAR, Instant.MAX);

    // A later claim accumulates but cannot reopen what an earlier one closed.
    var alsoClaimed = closed.invalidate(SEP);

    assertThat(alsoClaimed.validTo()).isEqualTo(JUN);
    assertThat(alsoClaimed.invalidations()).hasSize(2);
  }

  @Test
  void invalidate_withAnEarlierClaimMovesTheWindowEndBack() {
    var closed = TemporalValidity.of(MAR, SEP, MAR, Instant.MAX);

    assertThat(closed.invalidate(JUN).validTo()).isEqualTo(JUN);
  }

  @Test
  void claims_recordWhyAndOnWhoseAuthority() {
    var open = TemporalValidity.startingAt(MAR, MAR);

    var closed =
        open.invalidate(
            InvalidationClaim.causedBy(
                JUN, InvalidationReason.CONTRADICTED, "abc123", "writer-1", JUN));

    assertThat(closed.validTo()).isEqualTo(JUN);
    assertThat(closed.invalidations())
        .singleElement()
        .satisfies(
            claim -> {
              assertThat(claim.reason()).isEqualTo(InvalidationReason.CONTRADICTED);
              assertThat(claim.causeContentHash()).contains("abc123");
              assertThat(claim.writerId()).isEqualTo("writer-1");
            });
  }

  @Test
  void mergingClaimsInEitherOrderGivesTheSameWindow() {
    var base = TemporalValidity.startingAt(MAR, MAR);
    var early = InvalidationClaim.of(JUN, InvalidationReason.EXPIRED, "w1", JUN);
    var late = InvalidationClaim.of(SEP, InvalidationReason.CONTRADICTED, "w2", SEP);

    // Order-independence is what makes the model safe to replicate.
    assertThat(base.invalidate(early).invalidate(late).validTo())
        .isEqualTo(base.invalidate(late).invalidate(early).validTo());
  }

  @Test
  void supersede_rejectsInstantBeforeRecordedAt() {
    var v = TemporalValidity.startingAt(MAR, JUN);

    assertThatIllegalArgumentException().isThrownBy(() -> v.supersede(MAR));
  }

  @Test
  void valueEqualityAndHashCode() {
    var a = TemporalValidity.of(MAR, JUN, MAR, Instant.MAX);
    var b = TemporalValidity.of(MAR, JUN, MAR, Instant.MAX);

    assertThat(a).isEqualTo(b).hasSameHashCodeAs(b);
  }
}
