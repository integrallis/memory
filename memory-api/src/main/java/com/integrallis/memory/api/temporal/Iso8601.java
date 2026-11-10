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

import java.math.BigDecimal;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads an OKF timestamp (#367): "an ISO 8601 datetime with an explicit UTC offset" (OKF v0.2,
 * {@code GoogleCloudPlatform/knowledge-catalog/okf/SPEC.md} at {@code 62432a0}, lines 284-285), or
 * okf-agent-memory's {@code YYYY-MM-DD} date, read as the start of that date, UTC.
 *
 * <p>Every ISO 8601 spelling of a calendar datetime with an offset is read: the extended ({@code
 * 2026-12-31T18:30:00+05:30}) and basic ({@code 20261231T183000+0530}) formats; the offset as
 * {@code Z}, {@code ±hh:mm}, {@code ±hhmm} or {@code ±hh}; minutes-only precision; a decimal
 * fraction of the second after a full stop or a comma; and {@code 24:00:00}, the end of the day. A
 * value is refused, with the reason, when it has no offset (assuming UTC would move the instant),
 * when it names a leap second ({@code :60}, which an {@link Instant} cannot hold and whose intended
 * instant would be a guess), or when it is not ISO 8601 at all.
 */
public final class Iso8601 {

  private static final String FRACTION = "(?:[.,](\\d{1,9}))?";
  private static final Pattern EXTENDED =
      Pattern.compile(
          "(\\d{4})-(\\d{2})-(\\d{2})T(\\d{2}):(\\d{2})(?::(\\d{2})"
              + FRACTION
              + ")?(Z|[+-]\\d{2}(?::?\\d{2})?)?");
  private static final Pattern BASIC =
      Pattern.compile(
          "(\\d{4})(\\d{2})(\\d{2})T(\\d{2})(\\d{2})(?:(\\d{2})"
              + FRACTION
              + ")?(Z|[+-]\\d{2}(?:\\d{2})?)?");
  private static final Pattern DATE = Pattern.compile("(\\d{4})-(\\d{2})-(\\d{2})");

  /** Why a value could not be read. */
  public static final class Unreadable extends IllegalArgumentException {
    private static final long serialVersionUID = 1L;

    Unreadable(String value, String reason) {
      super("'" + value + "' " + reason);
    }
  }

  private Iso8601() {}

  /**
   * The instant a value names where a date is allowed as well as a datetime: {@code stale_after}
   * and {@code sources[].last_modified}, which okf-agent-memory writes as {@code YYYY-MM-DD}. A
   * date is the start of that date, UTC.
   *
   * @throws Unreadable with the reason, when the value is neither form
   */
  public static Instant parse(String value) {
    var text = value == null ? "" : value.strip();
    var date = DATE.matcher(text);
    if (date.matches()) {
      return calendarDate(text, date).atStartOfDay(ZoneOffset.UTC).toInstant();
    }
    return parseDateTime(text);
  }

  /**
   * The instant an ISO 8601 datetime with an offset names; a bare date is refused (#367). For
   * {@code generated.at} and {@code verified[].at}, where okf-agent-memory never wrote a date and
   * the normative text requires "an ISO 8601 datetime with an explicit UTC offset"
   * (SPEC.md:284-285): reading a date as midnight UTC would invent both the time and the offset.
   *
   * @throws Unreadable with the reason, when the value is not one
   */
  public static Instant parseDateTime(String value) {
    var text = value == null ? "" : value.strip();
    if (text.isEmpty()) {
      throw new Unreadable(text, "is empty");
    }
    if (DATE.matcher(text).matches()) {
      throw new Unreadable(
          text,
          "has no time of day and no UTC offset; OKF requires an ISO 8601 datetime with an"
              + " explicit offset here (SPEC.md:284-285)");
    }
    var m = EXTENDED.matcher(text);
    if (!m.matches()) {
      m = BASIC.matcher(text);
    }
    if (!m.matches()) {
      throw new Unreadable(
          text,
          "is not an ISO 8601 datetime with an offset (for example 2026-12-31T18:30:00Z) or a"
              + " YYYY-MM-DD date");
    }
    if (m.group(8) == null) {
      throw new Unreadable(
          text,
          "has no UTC offset; OKF requires one (SPEC.md:284-285), and assuming UTC would move the"
              + " instant");
    }
    var day = calendarDate(text, m);
    var hour = Integer.parseInt(m.group(4));
    var minute = Integer.parseInt(m.group(5));
    var second = m.group(6) == null ? 0 : Integer.parseInt(m.group(6));
    var nanos =
        m.group(7) == null
            ? 0
            : new BigDecimal("0." + m.group(7)).movePointRight(9).intValueExact();
    if (second == 60) {
      throw new Unreadable(
          text,
          "names a leap second (:60), which an instant cannot hold; reading it as the next second"
              + " or the previous one would be a guess");
    }
    LocalDateTime local;
    if (hour == 24) {
      if (minute != 0 || second != 0 || nanos != 0) {
        throw new Unreadable(text, "is not a time of day (24 is allowed only as 24:00:00)");
      }
      local = day.plusDays(1).atStartOfDay();
    } else {
      try {
        local = day.atTime(LocalTime.of(hour, minute, second, nanos));
      } catch (DateTimeException e) {
        throw new Unreadable(text, "is not a time of day");
      }
    }
    return local.toInstant(offset(text, m.group(8)));
  }

  private static LocalDate calendarDate(String text, Matcher m) {
    try {
      return LocalDate.of(
          Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)), Integer.parseInt(m.group(3)));
    } catch (DateTimeException e) {
      throw new Unreadable(text, "is not a calendar date");
    }
  }

  private static ZoneOffset offset(String text, String declared) {
    if (declared.equals("Z")) {
      return ZoneOffset.UTC;
    }
    var digits = declared.substring(1).replace(":", "");
    var hours = Integer.parseInt(digits.substring(0, 2));
    var minutes = digits.length() > 2 ? Integer.parseInt(digits.substring(2)) : 0;
    if (minutes > 59) {
      throw new Unreadable(text, "has an offset that is not one (minutes above 59)");
    }
    var sign = declared.charAt(0) == '-' ? -1 : 1;
    try {
      return ZoneOffset.ofHoursMinutes(sign * hours, sign * minutes);
    } catch (DateTimeException e) {
      throw new Unreadable(text, "has an offset beyond ±18:00");
    }
  }
}
