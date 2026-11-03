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

import java.time.Instant;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Set;

/**
 * A bi-temporal validity window over two independent, half-open timelines.
 *
 * <ul>
 *   <li><b>Valid time</b> {@code [validFrom, validTo)} — when the fact is true in the world.
 *   <li><b>Transaction time</b> {@code [recordedAt, expiredAt)} — when the system held the fact as
 *       its current knowledge.
 * </ul>
 *
 * <p>Keeping the two timelines separate is what lets memory answer "what is true now" and "what was
 * true then" from the same record, and resolve a contradiction by closing a window rather than
 * deleting history. See "Zep: A Temporal Knowledge Graph Architecture for Agent Memory" (arXiv
 * 2501.13956): a superseding fact closes the prior fact's validity instead of erasing it.
 *
 * <p>An open-ended timeline is represented by {@link Instant#MAX}; {@link #isOpenValidity()} and
 * {@link #isCurrentRecord()} report that state without exposing the sentinel. Instances are
 * immutable; {@link #invalidate(Instant)} and {@link #supersede(Instant)} return new values.
 *
 * <p>The end of the valid-time window is <em>derived</em>, not stored: {@link #validTo()} is the
 * earliest of the accumulated {@link InvalidationClaim}s. Keeping the evidence rather than the
 * conclusion preserves why a memory stopped being true, and makes two independent invalidations
 * merge by union instead of one overwriting the other.
 *
 * @param validFrom start of the real-world validity window, inclusive
 * @param invalidations evidence that the fact stopped being true; empty while it still holds
 * @param recordedAt time the fact became the current record, inclusive
 * @param expiredAt time the fact stopped being the current record, exclusive; {@link Instant#MAX}
 *     when still current
 */
public record TemporalValidity(
    Instant validFrom,
    Set<InvalidationClaim> invalidations,
    Instant recordedAt,
    Instant expiredAt) {

  /** Recorded as the author when a claim's origin is not known — a legacy or synthesised bound. */
  private static final String UNKNOWN_WRITER = "unknown";

  /** Validates the two windows are non-null and non-inverted. */
  public TemporalValidity {
    Objects.requireNonNull(validFrom, "validFrom");
    invalidations = Set.copyOf(Objects.requireNonNull(invalidations, "invalidations"));
    Objects.requireNonNull(recordedAt, "recordedAt");
    Objects.requireNonNull(expiredAt, "expiredAt");
    for (var claim : invalidations) {
      if (claim.at().isBefore(validFrom)) {
        throw new IllegalArgumentException(
            "invalidation " + claim.at() + " precedes validFrom " + validFrom);
      }
    }
    if (expiredAt.isBefore(recordedAt)) {
      throw new IllegalArgumentException(
          "expiredAt " + expiredAt + " precedes recordedAt " + recordedAt);
    }
  }

  /**
   * End of the real-world validity window, exclusive — the earliest claim, or {@link Instant#MAX}
   * while no claim has been made.
   *
   * <p>Taking the earliest is deliberate: the first credible evidence that a fact stopped being
   * true closes the window. It is also a lattice join, so replicas that learned of different
   * invalidations converge on the same answer regardless of the order they merge in.
   */
  public Instant validTo() {
    return invalidations.stream()
        .map(InvalidationClaim::at)
        .min(Comparator.naturalOrder())
        .orElse(Instant.MAX);
  }

  /**
   * Creates a validity window with explicit bounds on both timelines. A {@code validTo} short of
   * {@link Instant#MAX} is recorded as a single claim of unknown cause.
   */
  public static TemporalValidity of(
      Instant validFrom, Instant validTo, Instant recordedAt, Instant expiredAt) {
    Objects.requireNonNull(validTo, "validTo");
    if (validTo.equals(Instant.MAX)) {
      return new TemporalValidity(validFrom, Set.of(), recordedAt, expiredAt);
    }
    var claim =
        InvalidationClaim.of(validTo, InvalidationReason.SUPERSEDED, UNKNOWN_WRITER, recordedAt);
    return new TemporalValidity(validFrom, Set.of(claim), recordedAt, expiredAt);
  }

  /**
   * Creates a fact that is true from {@code validFrom} onward and current from {@code recordedAt}
   * onward, with both timelines open-ended.
   */
  public static TemporalValidity startingAt(Instant validFrom, Instant recordedAt) {
    return new TemporalValidity(validFrom, Set.of(), recordedAt, Instant.MAX);
  }

  /** Whether the fact was true in the world at {@code eventTime}. */
  public boolean isValidAt(Instant eventTime) {
    return !eventTime.isBefore(validFrom) && eventTime.isBefore(validTo());
  }

  /**
   * Whether the fact held at {@code eventTime} as this system knew it at {@code knownAt}: only the
   * invalidations recorded by then count (#26). An event that closed a claim is not known before it
   * was recorded, so a question asked as of earlier must not see the closure — the bitemporal
   * reading {@link #isValidAt(Instant)} alone cannot give, because it counts every claim.
   */
  public boolean isValidAt(Instant eventTime, Instant knownAt) {
    Objects.requireNonNull(knownAt, "knownAt");
    if (eventTime.isBefore(validFrom)) {
      return false;
    }
    var end =
        invalidations.stream()
            .filter(claim -> !claim.recordedAt().isAfter(knownAt))
            .map(InvalidationClaim::at)
            .min(Instant::compareTo)
            .orElse(Instant.MAX);
    return eventTime.isBefore(end);
  }

  /** Whether the fact was the system's current knowledge at {@code transactionTime}. */
  public boolean wasKnownAt(Instant transactionTime) {
    return !transactionTime.isBefore(recordedAt) && transactionTime.isBefore(expiredAt);
  }

  /** Whether the fact both held in the world and was known to the system at the given instants. */
  public boolean holdsAt(Instant eventTime, Instant transactionTime) {
    return isValidAt(eventTime) && wasKnownAt(transactionTime);
  }

  /** Whether the real-world validity window is still open — no invalidation has been claimed. */
  public boolean isOpenValidity() {
    return invalidations.isEmpty();
  }

  /** Whether this is still the current record (transaction window still open). */
  public boolean isCurrentRecord() {
    return expiredAt.equals(Instant.MAX);
  }

  /**
   * Closes the real-world validity window at {@code at}, recording that the fact stopped being true
   * then. Earlier queries still see it as valid; queries after {@code at} do not.
   *
   * @throws IllegalArgumentException if {@code at} is before {@link #validFrom()} or after an
   *     already-closed {@link #validTo()}
   */
  public TemporalValidity invalidate(Instant at) {
    Objects.requireNonNull(at, "at");
    return invalidate(
        InvalidationClaim.of(at, InvalidationReason.SUPERSEDED, UNKNOWN_WRITER, recordedAt));
  }

  /**
   * Records evidence that the memory stopped being true. Claims accumulate; the window closes at
   * the earliest of them, so a later claim never reopens a window an earlier one closed.
   *
   * @throws IllegalArgumentException if the claim predates {@link #validFrom()}
   */
  public TemporalValidity invalidate(InvalidationClaim claim) {
    Objects.requireNonNull(claim, "claim");
    if (claim.at().isBefore(validFrom)) {
      throw new IllegalArgumentException(
          "invalidation " + claim.at() + " precedes validFrom " + validFrom);
    }
    var merged = new LinkedHashSet<>(invalidations);
    merged.add(claim);
    return new TemporalValidity(validFrom, merged, recordedAt, expiredAt);
  }

  /**
   * Closes the transaction window at {@code transactionTime}, recording that the system stopped
   * holding this fact as current knowledge then, without changing whether it was ever true.
   *
   * @throws IllegalArgumentException if {@code transactionTime} is before {@link #recordedAt()}
   */
  public TemporalValidity supersede(Instant transactionTime) {
    Objects.requireNonNull(transactionTime, "transactionTime");
    if (transactionTime.isBefore(recordedAt)) {
      throw new IllegalArgumentException(
          "supersession " + transactionTime + " precedes recordedAt " + recordedAt);
    }
    return new TemporalValidity(validFrom, invalidations, recordedAt, transactionTime);
  }
}
