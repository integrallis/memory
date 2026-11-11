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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** #367 review round 3 (probe P7): what {@link Iso8601} reads is exactly what its docs say. */
class Iso8601Test {

  /** A format is one format: an extended datetime takes an extended offset, a basic one a basic. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "2026-06-30T14:00:00+0000",
        "2026-06-30T14:00:00-0530",
        "20260630T140000+00:00",
        "20260630T140000-05:30"
      })
  void mixedBasicAndExtendedFormatsAreRefusedAlike(String value) {
    assertThatThrownBy(() -> Iso8601.parse(value))
        .isInstanceOf(Iso8601.Unreadable.class)
        .hasMessageContaining("mixes the basic and extended formats");
  }

  @Test
  void eachFormatWithItsOwnOffsetIsRead() {
    assertThat(Iso8601.parse("2026-06-30T14:00:00+05:30"))
        .isEqualTo(Iso8601.parse("20260630T140000+0530"));
  }

  /** Calendar dates, years 0000 to 9999; week and ordinal dates are not read. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "10000-01-01T00:00:00Z",
        "+2026-06-30T14:00:00Z",
        "2026-W27-2T14:00:00Z",
        "2026-181T14:00:00Z",
        "20260630"
      })
  void onlyFourDigitCalendarDatesAreRead(String value) {
    assertThatThrownBy(() -> Iso8601.parse(value)).isInstanceOf(Iso8601.Unreadable.class);
  }

  /** The value echoed in a refusal is capped, so a huge input cannot make a huge message. */
  @Test
  void aRefusalEchoesAtMostAShortPrefixOfTheValue() {
    var big = "2026-06-30T14:00:00" + "9".repeat(5_000_000);

    assertThatThrownBy(() -> Iso8601.parse(big))
        .isInstanceOf(Iso8601.Unreadable.class)
        .satisfies(e -> assertThat(e.getMessage()).hasSizeLessThan(300).contains("5000019 chars"));
  }
}
