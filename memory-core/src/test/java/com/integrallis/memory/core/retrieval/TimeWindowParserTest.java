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

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.temporal.TemporalValidity;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * The question time-window parser (#68), deterministic and model-free.
 *
 * <p>Two fixtures. The first is published data: the first 20 temporal-reasoning questions of
 * LongMemEval-S, read from the committed run record, each with its question date and a window
 * hand-checked against the parser's documented rules. The second is hand-written here, one case per
 * rule, because the published questions exercise almost none of them.
 */
class TimeWindowParserTest {

  private static final Instant REF = Instant.parse("2026-04-15T10:30:00Z"); // a Wednesday

  private static final DateTimeFormatter QUESTION_DATE =
      DateTimeFormatter.ofPattern("yyyy/MM/dd '('EEE')' HH:mm", Locale.ENGLISH);

  private record Row(String id, Instant asked, String question, String start, String end) {}

  private static List<Row> longMemEvalFirst20() throws IOException {
    var rows = new ArrayList<Row>();
    try (var in =
        new BufferedReader(
            new InputStreamReader(
                Objects.requireNonNull(
                    TimeWindowParserTest.class.getResourceAsStream(
                        "/temporal/longmemeval-s-temporal-reasoning-first20.tsv")),
                StandardCharsets.UTF_8))) {
      String line;
      while ((line = in.readLine()) != null) {
        if (line.startsWith("#") || line.isBlank()) {
          continue;
        }
        var cells = line.split("\t", -1);
        var asked = LocalDateTime.parse(cells[1], QUESTION_DATE).atZone(ZoneOffset.UTC).toInstant();
        rows.add(new Row(cells[0], asked, cells[2], cells[3], cells[4]));
      }
    }
    return rows;
  }

  @Test
  void theLongMemEvalFixtureParsesToItsHandCheckedWindows() throws IOException {
    var rows = longMemEvalFirst20();
    assertThat(rows).hasSize(20);
    for (var row : rows) {
      var window = TimeWindowParser.parse(row.question(), row.asked());
      if (row.start().equals("-")) {
        assertThat(window).as(row.id() + ": " + row.question()).isEmpty();
      } else {
        assertThat(window).as(row.id() + ": " + row.question()).isPresent();
        assertThat(window.get().start()).isEqualTo(Instant.parse(row.start()));
        assertThat(window.get().end()).isEqualTo(Instant.parse(row.end()));
      }
    }
  }

  /**
   * The parser's hit rate on the published fixture, computed here rather than quoted: how many of
   * the 20 questions it reads a window from. Most LongMemEval temporal-reasoning questions ask for
   * arithmetic over dates ("how many days ago did I ...") and name no window at all.
   */
  @Test
  void theHitRateOnTheLongMemEvalFixtureIsOneInTwenty() throws IOException {
    var rows = longMemEvalFirst20();
    var hits =
        rows.stream()
            .filter(row -> TimeWindowParser.parse(row.question(), row.asked()).isPresent())
            .count();
    assertThat(hits).isEqualTo(1);
  }

  // Hand-written fixture, not published data: one case per documented rule. REF is 2026-04-15
  // (a Wednesday), so last week is Monday 2026-04-06 to Monday 2026-04-13.
  @ParameterizedTest(name = "{0}")
  @CsvSource(
      delimiter = '|',
      value = {
        "What did I eat on 2026-03-14? | 2026-03-14T00:00:00Z | 2026-03-15T00:00:00Z",
        "Where was I on March 14, 2025? | 2025-03-14T00:00:00Z | 2025-03-15T00:00:00Z",
        "Where was I on the 14th of March? | 2026-03-14T00:00:00Z | 2026-03-15T00:00:00Z",
        "What happened on May 2? | 2025-05-02T00:00:00Z | 2025-05-03T00:00:00Z",
        "What did I cook in March 2026? | 2026-03-01T00:00:00Z | 2026-04-01T00:00:00Z",
        "What did I cook in March? | 2026-03-01T00:00:00Z | 2026-04-01T00:00:00Z",
        "What did I do in June? | 2025-06-01T00:00:00Z | 2025-07-01T00:00:00Z",
        "Which trips did I take in 2025? | 2025-01-01T00:00:00Z | 2026-01-01T00:00:00Z",
        "What did I buy yesterday? | 2026-04-14T00:00:00Z | 2026-04-15T00:00:00Z",
        "What am I doing today? | 2026-04-15T00:00:00Z | 2026-04-16T00:00:00Z",
        "Who did I meet last week? | 2026-04-06T00:00:00Z | 2026-04-13T00:00:00Z",
        "What did I read this week? | 2026-04-13T00:00:00Z | 2026-04-20T00:00:00Z",
        "What did I spend last month? | 2026-03-01T00:00:00Z | 2026-04-01T00:00:00Z",
        "Where did I travel last year? | 2025-01-01T00:00:00Z | 2026-01-01T00:00:00Z",
        "Which films did I watch in the past two weeks? | 2026-04-01T00:00:00Z | 2026-04-16T00:00:00Z",
        "What did I fix in the last 10 days? | 2026-04-05T00:00:00Z | 2026-04-16T00:00:00Z",
        "What concerts did I attend in the past month? | 2026-03-15T00:00:00Z | 2026-04-16T00:00:00Z",
        "What did I buy three days ago? | 2026-04-12T00:00:00Z | 2026-04-13T00:00:00Z",
        "Who called me two weeks ago? | 2026-03-30T00:00:00Z | 2026-04-06T00:00:00Z",
        "What did I plant a month ago? | 2026-03-01T00:00:00Z | 2026-04-01T00:00:00Z",
        "What did I do last Saturday? | 2026-04-11T00:00:00Z | 2026-04-12T00:00:00Z",
        "What happened between March 2025 and May 2025? | 2025-03-01T00:00:00Z | 2025-06-01T00:00:00Z",
      })
  void eachRuleReadsItsWindow(String question, String start, String end) {
    var window = TimeWindowParser.parse(question, REF);
    assertThat(window).as(question).isPresent();
    assertThat(window.get().start()).as(question).isEqualTo(Instant.parse(start));
    assertThat(window.get().end()).as(question).isEqualTo(Instant.parse(end));
  }

  @ParameterizedTest(name = "{0}")
  @CsvSource(
      delimiter = '|',
      value = {
        "How many days ago did I meet Emma?",
        "What is the order of airlines I flew with from earliest to latest before today?",
        "May I ask what my favourite colour is?",
        "Which event happened first, my cousin's wedding or the party?",
        "What did I say about the band's march?",
        "Was it on February 30?",
      })
  void aQuestionNamingNoWindowHasNone(String question) {
    assertThat(TimeWindowParser.parse(question, REF)).as(question).isEmpty();
  }

  @Test
  void anOpenMemoryIsInsideOnlyWhenItHappenedInsideAndAClosedOneWhenItOverlaps() {
    var march = TimeWindowParser.parse("in March 2026", REF).orElseThrow();
    var recorded = Instant.parse("2026-04-01T00:00:00Z");
    assertThat(
            march.covers(
                TemporalValidity.startingAt(Instant.parse("2026-03-10T00:00:00Z"), recorded)))
        .isTrue();
    // Open since January: valid through March too, but it did not happen in March.
    assertThat(
            march.covers(
                TemporalValidity.startingAt(Instant.parse("2026-01-10T00:00:00Z"), recorded)))
        .isFalse();
    assertThat(
            march.covers(
                TemporalValidity.of(
                    Instant.parse("2026-02-20T00:00:00Z"),
                    Instant.parse("2026-03-05T00:00:00Z"),
                    recorded,
                    Instant.MAX)))
        .isTrue();
    assertThat(
            march.covers(
                TemporalValidity.of(
                    Instant.parse("2026-01-01T00:00:00Z"),
                    Instant.parse("2026-02-01T00:00:00Z"),
                    recorded,
                    Instant.MAX)))
        .isFalse();
  }

  @Test
  void theWindowNamesThePhrasesItWasReadFrom() {
    var window = TimeWindowParser.parse("What did I cook in March 2026 and last week?", REF);
    assertThat(window).isPresent();
    assertThat(window.get().phrases()).containsExactly("march 2026", "last week");
    assertThat(window.get().toString()).isEqualTo("2026-03-01T00:00:00Z/2026-04-13T00:00:00Z");
  }
}
