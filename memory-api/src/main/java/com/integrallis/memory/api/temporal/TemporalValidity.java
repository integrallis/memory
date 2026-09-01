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
import java.util.Objects;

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
 * @param validFrom start of the real-world validity window, inclusive
 * @param validTo end of the real-world validity window, exclusive; {@link Instant#MAX} when open
 * @param recordedAt time the fact became the current record, inclusive
 * @param expiredAt time the fact stopped being the current record, exclusive; {@link Instant#MAX}
 *     when still current
 */
public record TemporalValidity(
    Instant validFrom, Instant validTo, Instant recordedAt, Instant expiredAt) {

  /** Validates the two windows are non-null and non-inverted. */
  public TemporalValidity {
    Objects.requireNonNull(validFrom, "validFrom");
    Objects.requireNonNull(validTo, "validTo");
    Objects.requireNonNull(recordedAt, "recordedAt");
    Objects.requireNonNull(expiredAt, "expiredAt");
    if (validTo.isBefore(validFrom)) {
      throw new IllegalArgumentException("validTo " + validTo + " precedes validFrom " + validFrom);
    }
    if (expiredAt.isBefore(recordedAt)) {
      throw new IllegalArgumentException(
          "expiredAt " + expiredAt + " precedes recordedAt " + recordedAt);
    }
  }

  /** Creates a validity window with explicit bounds on both timelines. */
  public static TemporalValidity of(
      Instant validFrom, Instant validTo, Instant recordedAt, Instant expiredAt) {
    return new TemporalValidity(validFrom, validTo, recordedAt, expiredAt);
  }

  /**
   * Creates a fact that is true from {@code validFrom} onward and current from {@code recordedAt}
   * onward, with both timelines open-ended.
   */
  public static TemporalValidity startingAt(Instant validFrom, Instant recordedAt) {
    return new TemporalValidity(validFrom, Instant.MAX, recordedAt, Instant.MAX);
  }

  /** Whether the fact was true in the world at {@code eventTime}. */
  public boolean isValidAt(Instant eventTime) {
    return !eventTime.isBefore(validFrom) && eventTime.isBefore(validTo);
  }

  /** Whether the fact was the system's current knowledge at {@code transactionTime}. */
  public boolean wasKnownAt(Instant transactionTime) {
    return !transactionTime.isBefore(recordedAt) && transactionTime.isBefore(expiredAt);
  }

  /** Whether the fact both held in the world and was known to the system at the given instants. */
  public boolean holdsAt(Instant eventTime, Instant transactionTime) {
    return isValidAt(eventTime) && wasKnownAt(transactionTime);
  }

  /** Whether the real-world validity window is still open (no known end). */
  public boolean isOpenValidity() {
    return validTo.equals(Instant.MAX);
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
    if (at.isBefore(validFrom)) {
      throw new IllegalArgumentException("invalidation " + at + " precedes validFrom " + validFrom);
    }
    if (at.isAfter(validTo)) {
      throw new IllegalArgumentException(
          "invalidation " + at + " follows the closed validTo " + validTo);
    }
    return new TemporalValidity(validFrom, at, recordedAt, expiredAt);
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
    return new TemporalValidity(validFrom, validTo, recordedAt, transactionTime);
  }
}
