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
package com.integrallis.memory.security;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.security.PiiProtector.PiiType;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * #462 must not trade false positives for missed phone numbers. Every real phone number below that
 * main's phone pattern flagged ({@code bdc82dfa}: {@code \+?[0-9][0-9 ().-]{7,}[0-9]}, minus digit
 * runs containing an ISO date) must still be flagged. Main's pattern is the oracle, copied here
 * verbatim; an input it did not flag is not a regression and is skipped by the assertion.
 */
class NoRegressionAgainstMainPhonesTest {

  private static final Pattern MAIN_PHONE = Pattern.compile("\\+?[0-9][0-9 ().-]{7,}[0-9]");
  private static final Pattern MAIN_ISO_DATE = Pattern.compile("[0-9]{4}-[0-9]{2}-[0-9]{2}");

  private final RegexPiiProtector protector = new RegexPiiProtector();

  /** Real phone numbers in the formats people write them, in context. */
  static Stream<String> realPhones() {
    return Stream.concat(
        RegexPiiCorpusTest.rows().stream()
            .filter(row -> row.expected().contains("PHONE"))
            .map(RegexPiiCorpusTest.Row::text),
        List.of(
            "Call me at +1 415 555 0192 tomorrow.",
            "Her number is 415-555-0192.",
            "(415) 555-0192",
            "415.555.0192",
            "+1 (415) 555-0192",
            "+1-415-555-0192",
            "+1.415.555.0192",
            "1-800-555-0199",
            "4155550192",
            "+14155550192",
            "tel:+14155550192",
            "Phone:415-555-0192",
            "Tel. 415 555 0192",
            "415-555-0192 ext. 12",
            "415-555-0192x123",
            "https://wa.me/14155550192",
            "415-555-0192/415-555-0193",
            "+44 20 7946 0958",
            "+44 (0)20 7946 0958",
            "020 7946 0958",
            "07700 900123",
            "+33 1 23 45 67 89",
            "01 23 45 67 89",
            "01.23.45.67.89",
            "+33.1.23.45.67.89",
            "+49 30 901820",
            "030 901820",
            "+49 (0)30 901820",
            "612 345 678",
            "+34 612 345 678",
            "+39 06 6982 1234",
            "+61 2 9374 4000",
            "(02) 9374 4000",
            "+81 3-1234-5678",
            "03-1234-5678",
            "+86 10 1234 5678",
            "+91 98765 43210",
            "+55 11 91234-5678",
            "+7 495 123-45-67",
            "+353 1 234 5678",
            // Review of #487: the first #479 rules missed these.
            "Tel: 1131234567",
            "Delhi landline 1123456789",
            "UK office 1632960123",
            "Egypt mobile 1012345678",
            "phone_at: 4155550192",
            "created_at 2125550192 is the desk",
            "His number 0-306-40615-2",
            // Review of #487 at 23c76e4a: area codes 201-209 after a timestamp label.
            "created_at 2025550192 is the DC desk",
            "updated 2015550123 for the Newark office",
            "time: 2065550100 is the Seattle line")
            .stream());
  }

  private static boolean mainFlagged(String text) {
    var matcher = MAIN_PHONE.matcher(text);
    while (matcher.find()) {
      if (!MAIN_ISO_DATE.matcher(matcher.group()).find()) {
        return true;
      }
    }
    return false;
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("realPhones")
  void aPhoneMainFlaggedIsStillFlagged(String text) {
    if (!mainFlagged(text)) {
      return;
    }
    assertThat(protector.inspect(text))
        .as("main flagged a phone in '%s'; the new patterns must too", text)
        .anyMatch(finding -> finding.type() == PiiType.PHONE);
  }
}
