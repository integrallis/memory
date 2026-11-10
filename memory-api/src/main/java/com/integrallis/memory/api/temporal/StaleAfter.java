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
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * The instant from which an author says a memory needs re-checking (#58), under OKF's own key:
 * {@code stale_after}.
 *
 * <p><b>Two spellings, one rule.</b> The normative OKF v0.2 text ({@code
 * GoogleCloudPlatform/knowledge-catalog/okf/SPEC.md} at {@code 62432a0}, §5 and §5.5) makes {@code
 * stale_after} "an absolute instant", an ISO 8601 datetime with an explicit offset, and a concept
 * stale when {@code now >= stale_after}. okf-agent-memory (at {@code d0139dc}), and the v0.2 text
 * before {@code 62432a0}, wrote a {@code YYYY-MM-DD} date and read it as stale when {@code today >=
 * stale_after}. Both are read (#367), through {@link Iso8601}: a datetime is its instant, in any
 * ISO 8601 spelling (extended or basic format, {@code Z}, {@code ±hh:mm}, {@code ±hhmm} or {@code
 * ±hh}), and a date is the start of that date, UTC, which is when {@code today >= date} first
 * holds. A datetime without an offset, or naming a leap second, is not read, and {@link #problem}
 * says why.
 *
 * <p><b>Stored as written.</b> The metadata keeps the author's text ({@link #declared(String)}
 * strips surrounding space and nothing else), so {@code 2026-12-31T00:00:00+00:00} is not rewritten
 * to {@code 2026-12-31T00:00:00Z}, and an export writes back exactly what was read. Only the
 * instant is derived.
 *
 * <p><b>What it does.</b> Lifecycle maintenance closes a stale memory's validity with an {@link
 * InvalidationReason#STALE} claim whose {@code at} is {@link #staleAt(Map)}: retirement by claim,
 * never deletion, so the memory stays answerable as of any earlier time. Re-asserting the memory
 * (the same content with a later instant, or with none) has a different content hash, so it is
 * admitted as a new current memory instead of being deduplicated against the stale one, and it
 * reappears.
 *
 * <p>Carried on the record's metadata under {@link #KEY}, like {@code Trust}, and part of the
 * content hash.
 */
public final class StaleAfter {

  /** Metadata key carrying the authored value, as written. OKF's key, verbatim. */
  public static final String KEY = "stale_after";

  private StaleAfter() {}

  /**
   * The instant one declared value names.
   *
   * @return the instant of an ISO 8601 datetime with an offset, or the start (UTC) of a {@code
   *     YYYY-MM-DD} date; empty when the value is absent or neither. An unreadable value retires
   *     nothing: guessing one would retire a memory on a schedule nobody wrote.
   */
  public static Optional<Instant> parse(String declared) {
    if (declared == null || declared.isBlank()) {
      return Optional.empty();
    }
    try {
      return Optional.of(Iso8601.parse(declared));
    } catch (Iso8601.Unreadable unreadable) {
      return Optional.empty();
    }
  }

  /**
   * Why one declared value cannot be read, for a caller that must say so (an import report, a
   * validator finding, a refused request).
   *
   * @return the reason, or empty when the value is absent or readable
   */
  public static Optional<String> problem(String declared) {
    if (declared == null || declared.isBlank()) {
      return Optional.empty();
    }
    try {
      Iso8601.parse(declared);
      return Optional.empty();
    } catch (Iso8601.Unreadable unreadable) {
      return Optional.of(unreadable.getMessage());
    }
  }

  /**
   * The value to store for one declared value: the author's text, stripped of surrounding space,
   * when it is readable.
   *
   * @return the text to store under {@link #KEY}, or empty when {@link #parse} cannot read it
   */
  public static Optional<String> declared(String declared) {
    return parse(declared).map(instant -> declared.strip());
  }

  /** The stored text of this metadata's value, when it is readable. */
  public static Optional<String> declared(Map<String, String> metadata) {
    return metadata == null ? Optional.empty() : declared(metadata.get(KEY));
  }

  /** The instant this metadata's memory becomes stale, or empty when it declares none. */
  public static Optional<Instant> staleAt(Map<String, String> metadata) {
    return metadata == null ? Optional.empty() : parse(metadata.get(KEY));
  }

  /** Whether this metadata's memory is stale at {@code now}: {@code now >= stale_after}. */
  public static boolean isStaleAt(Map<String, String> metadata, Instant now) {
    Objects.requireNonNull(now, "now");
    return staleAt(metadata).map(at -> !now.isBefore(at)).orElse(false);
  }
}
