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

import java.time.Instant;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * #367 review: {@code stale_after} is "an ISO 8601 datetime with an explicit UTC offset" (OKF v0.2,
 * SPEC.md:284-285 at {@code 62432a0}). The ISO 8601 spellings {@link Iso8601} reads are read, at
 * non-midnight times and non-UTC offsets, and a value that is not one says why.
 */
class StaleAfterTest {

  @ParameterizedTest
  @CsvSource({
    // extended format, every offset spelling
    "2026-12-31T18:30:00Z,           2026-12-31T18:30:00Z",
    "2026-12-31T18:30:00+00:00,      2026-12-31T18:30:00Z",
    "20261231T183000+0000,          2026-12-31T18:30:00Z",
    "2026-12-31T18:30:00+00,         2026-12-31T18:30:00Z",
    "2026-12-31T18:30:00-00:00,      2026-12-31T18:30:00Z",
    "2027-01-01T00:00:00+05:30,      2026-12-31T18:30:00Z",
    "20261231T133000-0500,          2026-12-31T18:30:00Z",
    "2026-12-31T20:30:00+02,         2026-12-31T18:30:00Z",
    // reduced precision and decimal fractions (comma or full stop)
    "2026-12-31T18:30Z,              2026-12-31T18:30:00Z",
    "2026-12-31T18:30:00.250Z,       2026-12-31T18:30:00.250Z",
    "'2026-12-31T18:30:00,250+00:00', 2026-12-31T18:30:00.250Z",
    // basic (compact) format
    "20261231T183000Z,               2026-12-31T18:30:00Z",
    "20261231T1830Z,                 2026-12-31T18:30:00Z",
    "20270101T000000+0530,           2026-12-31T18:30:00Z",
    "20261231T183000.5-05,           2026-12-31T23:30:00.500Z",
    // end of day
    "2026-12-31T24:00:00Z,           2027-01-01T00:00:00Z",
    // okf-agent-memory's date, the start of that date, UTC
    "2026-12-31,                     2026-12-31T00:00:00Z"
  })
  void everyIso8601SpellingOfAnInstantWithAnOffsetIsRead(String declared, String instant) {
    assertThat(StaleAfter.parse(declared)).as(declared).contains(Instant.parse(instant));
    assertThat(StaleAfter.problem(declared)).as(declared).isEmpty();
    // Stored as written: only the instant is derived.
    assertThat(StaleAfter.declared(declared)).contains(declared.strip());
  }

  @ParameterizedTest
  @CsvSource({
    "2016-12-31T23:59:60Z,      leap second",
    "20161231T235960Z,          leap second",
    "2026-12-31T18:30:00,       no UTC offset",
    "20261231T183000,           no UTC offset",
    "2026-12-31t18:30:00z,      not an ISO 8601",
    "2026-02-30T00:00:00Z,      not a calendar date",
    "2026-12-31T25:00:00Z,      not a time of day",
    "2026-12-31T24:00:01Z,      not a time of day",
    "2026-12-31T18:30:00+19:00, offset",
    "2026-12-31T183000Z,        not an ISO 8601",
    "next spring,               not an ISO 8601"
  })
  void aValueThatIsNotOneIsRefusedAndSaysWhy(String declared, String reason) {
    assertThat(StaleAfter.parse(declared)).as(declared).isEmpty();
    assertThat(StaleAfter.problem(declared))
        .as(declared)
        .hasValueSatisfying(p -> assertThat(p).contains(reason));
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "  "})
  void absentIsNeitherAnInstantNorAProblem(String declared) {
    assertThat(StaleAfter.parse(declared)).isEmpty();
    assertThat(StaleAfter.problem(declared)).isEmpty();
  }
}
