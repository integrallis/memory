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
package com.integrallis.memory.core.retrieval;

import com.integrallis.memory.api.temporal.TemporalValidity;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.Month;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads the time window a question names (#68): a deterministic parser, no model.
 *
 * <p>English only, calendar arithmetic in UTC, against a reference instant (the instant the
 * question is asked as of). What it reads, in this order, each phrase consumed once:
 *
 * <ul>
 *   <li>an ISO date ({@code 2026-03-14}): that day;
 *   <li>a month and day, with or without a year ({@code March 14, 2026}, {@code 14th of March}):
 *       that day;
 *   <li>a month with a year ({@code March 2026}), or a month after a preposition or {@code
 *       last}/{@code this} ({@code in March}, {@code last May}): that month;
 *   <li>a year after a preposition ({@code in 2025}): that year;
 *   <li>{@code today}, {@code yesterday}: that day ({@code before today} names no window);
 *   <li>{@code last}/{@code previous} {@code week|month|year}: the previous calendar unit (weeks
 *       start on Monday); {@code this week|month|year}: the current one;
 *   <li>{@code the past|last N days|weeks|months|years} and {@code the past week|month|year}:
 *       rolling, from N units before the reference day to the end of it;
 *   <li>{@code N days|weeks|months|years ago}: the calendar unit N back;
 *   <li>{@code last Saturday} (any weekday): the most recent such day before the reference day.
 * </ul>
 *
 * <p>A month or day without a year is the most recent one that starts at or before the reference.
 * Several phrases give their union, from the earliest start to the latest end. A question naming no
 * phrase has no window: "how many days ago did I ..." asks for arithmetic over a date, not for
 * memories inside a span, and is left alone.
 *
 * <p>Relative dates inside stored memories ("two weeks ago" written in a turn) are not normalised
 * here; that is ingest-time work this parser does not do.
 */
public final class TimeWindowParser {

  /**
   * A half-open window of event time, {@code [start, end)}.
   *
   * @param start inclusive
   * @param end exclusive
   * @param phrases the question's words each part of the window was read from, in reading order
   */
  public record Window(Instant start, Instant end, List<String> phrases) {

    public Window {
      Objects.requireNonNull(start, "start");
      Objects.requireNonNull(end, "end");
      if (!start.isBefore(end)) {
        throw new IllegalArgumentException("start must be before end: " + start + " " + end);
      }
      phrases = List.copyOf(phrases);
    }

    /**
     * Whether a memory with this validity happened inside the window. A memory whose valid time is
     * still open is anchored at its start, its event time: an open memory from last year is valid
     * through March too, and counting it would put nearly every memory in every past window. A
     * closed one counts when its valid time overlaps the window.
     */
    public boolean covers(TemporalValidity validity) {
      var from = validity.validFrom();
      if (validity.isOpenValidity()) {
        return !from.isBefore(start) && from.isBefore(end);
      }
      return from.isBefore(end) && validity.validTo().isAfter(start);
    }

    /** {@code start/end}, ISO-8601 interval form. */
    @Override
    public String toString() {
      return start + "/" + end;
    }
  }

  private static final String MONTHS =
      "(january|february|march|april|may|june|july|august|september|october|november|december"
          + "|jan|feb|mar|apr|jun|jul|aug|sep|sept|oct|nov|dec)";
  private static final String NUMBER =
      "(\\d{1,3}|a|an|one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve)";
  private static final String UNIT = "(day|week|month|year)s?";
  private static final String WEEKDAY =
      "(monday|tuesday|wednesday|thursday|friday|saturday|sunday)";
  private static final String MONTH_CUE =
      "(?:in|during|on|of|since|by|from|until|through|between|and|to|before|after|last|this"
          + "|early|mid|late)";

  private static final Pattern ISO_DATE = Pattern.compile("\\b(\\d{4})-(\\d{2})-(\\d{2})\\b");
  private static final Pattern MONTH_DAY =
      Pattern.compile(
          "\\b" + MONTHS + "\\.?\\s+(\\d{1,2})(?:st|nd|rd|th)?\\b(?:,?\\s+(\\d{4})\\b)?");
  private static final Pattern DAY_MONTH =
      Pattern.compile(
          "\\b(\\d{1,2})(?:st|nd|rd|th)?\\s+(?:of\\s+)?" + MONTHS + "\\b(?:,?\\s+(\\d{4})\\b)?");
  private static final Pattern MONTH_YEAR =
      Pattern.compile("\\b" + MONTHS + "\\.?,?\\s+(?:of\\s+)?(\\d{4})\\b");
  private static final Pattern CUED_MONTH =
      Pattern.compile("\\b" + MONTH_CUE + "\\s+(?:the\\s+month\\s+of\\s+)?" + MONTHS + "\\b");
  private static final Pattern CUED_YEAR =
      Pattern.compile("\\b(?:in|during|since|of|from|until|by|through)\\s+((?:19|20|21)\\d{2})\\b");
  // "before today" and "until today" bound nothing but the present: no window.
  private static final Pattern TODAY =
      Pattern.compile("(?<!before\\s)(?<!until\\s)\\b(today|tonight|yesterday)\\b");
  private static final Pattern ROLLING =
      Pattern.compile("\\b(?:the\\s+)?(?:past|last|previous)\\s+" + NUMBER + "\\s+" + UNIT + "\\b");
  private static final Pattern PAST_UNIT =
      Pattern.compile("\\b(?:the\\s+)?past\\s+(day|week|month|year)\\b");
  private static final Pattern CALENDAR_UNIT =
      Pattern.compile("\\b(last|previous|this)\\s+(week|month|year)\\b");
  private static final Pattern AGO = Pattern.compile("\\b" + NUMBER + "\\s+" + UNIT + "\\s+ago\\b");
  private static final Pattern LAST_WEEKDAY =
      Pattern.compile("\\b(?:last|previous)\\s+" + WEEKDAY + "\\b");

  private static final Map<String, Integer> WORDS =
      Map.ofEntries(
          Map.entry("a", 1),
          Map.entry("an", 1),
          Map.entry("one", 1),
          Map.entry("two", 2),
          Map.entry("three", 3),
          Map.entry("four", 4),
          Map.entry("five", 5),
          Map.entry("six", 6),
          Map.entry("seven", 7),
          Map.entry("eight", 8),
          Map.entry("nine", 9),
          Map.entry("ten", 10),
          Map.entry("eleven", 11),
          Map.entry("twelve", 12));

  private TimeWindowParser() {}

  /**
   * The window {@code question} names, read against {@code reference}, or empty when it names none.
   */
  public static Optional<Window> parse(String question, Instant reference) {
    Objects.requireNonNull(question, "question");
    Objects.requireNonNull(reference, "reference");
    var text = question.toLowerCase(Locale.ROOT);
    var today = LocalDate.ofInstant(reference, ZoneOffset.UTC);
    var reading = new Reading(text);

    reading.each(
        ISO_DATE,
        m -> {
          var day =
              LocalDate.of(
                  Integer.parseInt(m.group(1)),
                  Integer.parseInt(m.group(2)),
                  Integer.parseInt(m.group(3)));
          return days(day, 1);
        });
    reading.each(
        MONTH_DAY, m -> dayOf(month(m.group(1)), Integer.parseInt(m.group(2)), m.group(3), today));
    reading.each(
        DAY_MONTH, m -> dayOf(month(m.group(2)), Integer.parseInt(m.group(1)), m.group(3), today));
    reading.each(
        MONTH_YEAR,
        m -> monthSpan(LocalDate.of(Integer.parseInt(m.group(2)), month(m.group(1)), 1)));
    reading.each(CUED_MONTH, m -> monthSpan(latestMonth(month(m.group(1)), today)));
    reading.each(
        CUED_YEAR,
        m -> {
          var year = LocalDate.of(Integer.parseInt(m.group(1)), 1, 1);
          return span(year, year.plusYears(1));
        });
    reading.each(
        TODAY, m -> "yesterday".equals(m.group(1)) ? days(today.minusDays(1), 1) : days(today, 1));
    reading.each(
        ROLLING, m -> span(today.minus(number(m.group(1)), unit(m.group(2))), today.plusDays(1)));
    reading.each(PAST_UNIT, m -> span(today.minus(1, unit(m.group(1))), today.plusDays(1)));
    reading.each(
        CALENDAR_UNIT,
        m -> calendarUnit(today, unit(m.group(2)), "this".equals(m.group(1)) ? 0 : 1));
    reading.each(AGO, m -> calendarUnit(today, unit(m.group(2)), number(m.group(1))));
    reading.each(
        LAST_WEEKDAY,
        m -> {
          var weekday = DayOfWeek.valueOf(m.group(1).toUpperCase(Locale.ROOT));
          return days(today.with(TemporalAdjusters.previous(weekday)), 1);
        });
    return reading.window();
  }

  /** The phrases read so far and the text they were read from, each phrase consumed once. */
  private static final class Reading {
    private final String text;
    private final boolean[] consumed;
    private final List<Span> spans = new ArrayList<>();

    Reading(String text) {
      this.text = text;
      this.consumed = new boolean[text.length()];
    }

    void each(Pattern pattern, java.util.function.Function<Matcher, Span> read) {
      var matcher = pattern.matcher(text);
      while (matcher.find()) {
        if (taken(matcher.start(), matcher.end())) {
          continue;
        }
        // Consumed even when it is no date: "February 30" names no window, and must not fall
        // through to "February".
        java.util.Arrays.fill(consumed, matcher.start(), matcher.end(), true);
        try {
          spans.add(read.apply(matcher).named(text.substring(matcher.start(), matcher.end())));
        } catch (java.time.DateTimeException | IllegalArgumentException invalid) {
          // not a date, so not a window
        }
      }
    }

    private boolean taken(int from, int to) {
      for (var i = from; i < to; i++) {
        if (consumed[i]) {
          return true;
        }
      }
      return false;
    }

    Optional<Window> window() {
      if (spans.isEmpty()) {
        return Optional.empty();
      }
      var start = spans.getFirst().start();
      var end = spans.getFirst().end();
      var phrases = new ArrayList<String>();
      for (var span : spans) {
        start = span.start().isBefore(start) ? span.start() : start;
        end = span.end().isAfter(end) ? span.end() : end;
        phrases.add(span.phrase());
      }
      return Optional.of(new Window(start, end, phrases));
    }
  }

  /** One phrase's window, before the union. */
  private record Span(Instant start, Instant end, String phrase) {
    Span named(String words) {
      return new Span(start, end, words.strip());
    }
  }

  private static Span span(LocalDate from, LocalDate to) {
    return new Span(
        from.atStartOfDay().toInstant(ZoneOffset.UTC),
        to.atStartOfDay().toInstant(ZoneOffset.UTC),
        "");
  }

  private static Span days(LocalDate day, int count) {
    return span(day, day.plusDays(count));
  }

  private static Span monthSpan(LocalDate first) {
    return span(first, first.plusMonths(1));
  }

  /** A day named by month and day, in the year given or else the latest one not after today. */
  private static Span dayOf(Month month, int dayOfMonth, String year, LocalDate today) {
    if (year != null) {
      return days(LocalDate.of(Integer.parseInt(year), month, dayOfMonth), 1);
    }
    var day = LocalDate.of(today.getYear(), month, dayOfMonth);
    return days(day.isAfter(today) ? day.minusYears(1) : day, 1);
  }

  /** The first day of the latest {@code month} that starts at or before {@code today}. */
  private static LocalDate latestMonth(Month month, LocalDate today) {
    var first = LocalDate.of(today.getYear(), month, 1);
    return first.isAfter(today) ? first.minusYears(1) : first;
  }

  /** The calendar unit holding {@code today}, moved {@code back} units into the past. */
  private static Span calendarUnit(LocalDate today, ChronoUnit unit, long back) {
    var start =
        switch (unit) {
          case DAYS -> today;
          case WEEKS -> today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
          case MONTHS -> today.withDayOfMonth(1);
          case YEARS -> today.withDayOfYear(1);
          default -> throw new IllegalArgumentException("unit " + unit);
        };
    start = start.minus(back, unit);
    return span(start, start.plus(1, unit));
  }

  private static Month month(String name) {
    for (var month : Month.values()) {
      if (month.name().toLowerCase(Locale.ROOT).startsWith(name)) {
        return month;
      }
    }
    throw new IllegalArgumentException("not a month: " + name);
  }

  private static ChronoUnit unit(String name) {
    return switch (name) {
      case "day" -> ChronoUnit.DAYS;
      case "week" -> ChronoUnit.WEEKS;
      case "month" -> ChronoUnit.MONTHS;
      case "year" -> ChronoUnit.YEARS;
      default -> throw new IllegalArgumentException("not a unit: " + name);
    };
  }

  private static long number(String word) {
    var named = WORDS.get(word);
    return named != null ? named : Long.parseLong(word);
  }
}
