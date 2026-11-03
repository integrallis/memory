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
package com.integrallis.memory.api.provenance;

import java.util.Objects;

/**
 * What a {@link Validator} found when it checked a memory against its source of truth (#25).
 *
 * @param outcome confirmed, refuted, or unresolvable
 * @param evidence what the validator saw, for the verification note and the journal
 */
public record Validation(Outcome outcome, String evidence) {

  /**
   * Metadata key a recalled memory carries its latest outcome under, on the copy handed out — so a
   * reader can see "unresolvable" rather than mistake it for confirmed.
   */
  public static final String STATUS_KEY = "validation";

  /** The three things a check can conclude. */
  public enum Outcome {
    /** The source of truth still says what the memory says. */
    CONFIRMED,
    /** The source of truth says otherwise; the memory is not handed out. */
    REFUTED,
    /** The source of truth could not be consulted, or does not cover this memory. */
    UNRESOLVABLE
  }

  public Validation {
    Objects.requireNonNull(outcome, "outcome");
    evidence = evidence == null ? "" : evidence;
  }

  /** The trust a confirmation can raise a memory to; refutation and unresolvable raise nothing. */
  public Trust conferred(Trust current) {
    return outcome == Outcome.CONFIRMED && current.compareTo(Trust.CORROBORATED) < 0
        ? Trust.CORROBORATED
        : current;
  }
}
