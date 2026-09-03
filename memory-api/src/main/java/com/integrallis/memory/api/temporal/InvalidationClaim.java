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
import java.util.Optional;

/**
 * Evidence that a memory stopped being true: when, why, and on whose authority.
 *
 * <p>Claims are <em>accumulated</em>, not overwritten, and the validity window is derived from them
 * — the earliest claim closes it. Recording the evidence rather than just the resulting timestamp
 * costs almost nothing and buys three things a bare {@code validTo} cannot: the reason survives, so
 * a contradiction can be surfaced differently from an expiry; the cause is traceable, so "what
 * replaced this?" is answerable; and two independent invalidations merge by union rather than one
 * silently overwriting the other, which is what makes the model safe to replicate.
 *
 * @param at when the memory stopped being true in the world
 * @param reason why it stopped being true
 * @param causeContentHash the memory that caused this, if there was one
 * @param writerId who recorded the claim
 * @param recordedAt when the claim itself was recorded
 * @param provenanceRef opaque reference to the record of how this claim was decided — a curation
 *     pipeline's deliberation log, a review ticket, an audit entry. The library attaches and
 *     round-trips it; it never interprets it.
 */
public record InvalidationClaim(
    Instant at,
    InvalidationReason reason,
    Optional<String> causeContentHash,
    String writerId,
    Instant recordedAt,
    Optional<String> provenanceRef) {

  public InvalidationClaim {
    Objects.requireNonNull(at, "at");
    Objects.requireNonNull(reason, "reason");
    Objects.requireNonNull(causeContentHash, "causeContentHash");
    Objects.requireNonNull(writerId, "writerId");
    if (writerId.isBlank()) {
      throw new IllegalArgumentException("writerId must not be blank");
    }
    Objects.requireNonNull(recordedAt, "recordedAt");
    Objects.requireNonNull(provenanceRef, "provenanceRef");
  }

  /** A claim with no identified cause — an expiry or a bare retraction. */
  public static InvalidationClaim of(
      Instant at, InvalidationReason reason, String writerId, Instant recordedAt) {
    return new InvalidationClaim(
        at, reason, Optional.empty(), writerId, recordedAt, Optional.empty());
  }

  /** A claim caused by another memory, identified by its content hash. */
  public static InvalidationClaim causedBy(
      Instant at,
      InvalidationReason reason,
      String causeContentHash,
      String writerId,
      Instant recordedAt) {
    Objects.requireNonNull(causeContentHash, "causeContentHash");
    return new InvalidationClaim(
        at, reason, Optional.of(causeContentHash), writerId, recordedAt, Optional.empty());
  }

  /** The same claim carrying a reference to the record of how it was decided. */
  public InvalidationClaim withProvenance(String ref) {
    Objects.requireNonNull(ref, "ref");
    if (ref.isBlank()) {
      throw new IllegalArgumentException("provenance ref must not be blank");
    }
    return new InvalidationClaim(
        at, reason, causeContentHash, writerId, recordedAt, Optional.of(ref));
  }
}
