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
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * The date from which an author says a memory needs re-checking (#58), under OKF's own key: {@code
 * stale_after: YYYY-MM-DD}.
 *
 * <p><b>When it bites.</b> A memory is stale from the <em>start</em> of its {@code stale_after}
 * date, UTC. The OKF reference validator reports a concept as stale when {@code today >=
 * stale_after} ({@code OkfValidator}, the port of {@code okf validate}), and this reads the date
 * the same way, so the store and a validator never disagree about the same file.
 *
 * <p><b>What it does.</b> Lifecycle maintenance closes a stale memory's validity with an {@link
 * InvalidationReason#STALE} claim whose {@code at} is {@link #staleAt(LocalDate)}: retirement by
 * claim, never deletion, so the memory stays answerable as of any earlier time. Re-asserting the
 * memory (the same content with a later date, or with none) has a different content hash, so it is
 * admitted as a new current memory instead of being deduplicated against the stale one, and it
 * reappears.
 *
 * <p>Carried on the record's metadata under {@link #KEY}, like {@code Trust}, and part of the
 * content hash.
 */
public final class StaleAfter {

  /** Metadata key carrying the authored date as {@code YYYY-MM-DD}. OKF's key, verbatim. */
  public static final String KEY = "stale_after";

  private StaleAfter() {}

  /**
   * The date a memory's metadata declares.
   *
   * @return the date, or empty when none is declared or the value is not an ISO {@code YYYY-MM-DD}
   *     date. An unreadable date retires nothing: guessing one would retire a memory on a schedule
   *     nobody wrote.
   */
  public static Optional<LocalDate> of(Map<String, String> metadata) {
    if (metadata == null) {
      return Optional.empty();
    }
    return parse(metadata.get(KEY));
  }

  /** One date in OKF's {@code YYYY-MM-DD} form, or empty when it is not one. */
  public static Optional<LocalDate> parse(String declared) {
    if (declared == null || declared.isBlank()) {
      return Optional.empty();
    }
    try {
      return Optional.of(LocalDate.parse(declared.strip()));
    } catch (DateTimeParseException unreadable) {
      return Optional.empty();
    }
  }

  /** The instant a memory with this date becomes stale: the start of the date, UTC. */
  public static Instant staleAt(LocalDate date) {
    Objects.requireNonNull(date, "date");
    return date.atStartOfDay(ZoneOffset.UTC).toInstant();
  }

  /** The instant this metadata's memory becomes stale, or empty when it declares no date. */
  public static Optional<Instant> staleAt(Map<String, String> metadata) {
    return of(metadata).map(StaleAfter::staleAt);
  }

  /** Whether this metadata's memory is stale at {@code now}. */
  public static boolean isStaleAt(Map<String, String> metadata, Instant now) {
    Objects.requireNonNull(now, "now");
    return staleAt(metadata).map(at -> !now.isBefore(at)).orElse(false);
  }

  /** The date as it is stored, and as OKF writes it. */
  public static String declared(LocalDate date) {
    return Objects.requireNonNull(date, "date").toString();
  }
}
