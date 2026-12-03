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

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Review of PR #477 (#462): real phone numbers that origin/main flagged and the new phone pattern
 * misses. Every input here is detected as PHONE by the base branch's RegexPiiProtector; after the
 * PR each returns no finding, so the record is stored INTERNAL and readable by agent principals.
 */
class Review477PiiAdversarialTest {

  private final RegexPiiProtector protector = new RegexPiiProtector();

  @ParameterizedTest
  @ValueSource(
      strings = {
        // 9-digit national numbers grouped 3-3-3 (ES/FR/PT mobiles): refused as "thousands"
        "Mi movil es 612 345 678.",
        // NANP with a dotted country code: refused because '.' is only accepted as 415.555.0192
        "Reach her at +1.415.555.0192 after five.",
        // RFC 3966 tel: URI: the ':' lookbehind refuses it
        "Contact: tel:+14155550192",
        // a label glued to the number with a colon
        "Phone:415-555-0192",
        // an extension written as x123: the trailing \\w lookahead refuses the whole number
        "Call 415-555-0192x123 for billing",
        // a click-to-chat URL carries the number after '/'
        "Message me at https://wa.me/14155550192 today",
        // two numbers separated by a slash
        "Reach 415-555-0192/415-555-0193",
      })
  void aRealPhoneNumberIsStillAFinding(String text) {
    assertThat(protector.inspect(text))
        .as("PII findings in: %s", text)
        .anyMatch(f -> f.type() == PiiProtector.PiiType.PHONE);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        // a public IPv6 address identifies a subscriber's connection as a public IPv4 does; never
        // detected (pre-existing, not a regression)
        "client 2607:f8b0:4005:80a::200e connected",
      })
  void aPublicIpv6AddressIsAFinding(String text) {
    assertThat(protector.inspect(text))
        .as("PII findings in: %s", text)
        .anyMatch(f -> f.type() == PiiProtector.PiiType.IP_ADDRESS);
  }
}
