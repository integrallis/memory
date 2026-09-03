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
import org.junit.jupiter.api.Test;

/**
 * The pattern floor's precision at its known trouble spots. Recall breadth is inherently limited
 * for regexes (the class javadoc says so); what these tests pin is that the patterns do not cry
 * wolf on the shapes real memories actually carry.
 */
class RegexPiiProtectorTest {

  private final RegexPiiProtector protector = new RegexPiiProtector();

  @Test
  void timestampPrefixesAreNotPhoneNumbers() {
    // Benchmark drivers prefix every stored memory with exactly this shape
    // (*_memory_server.py:853, PORTING.md). Found live: the greedy phone pattern ate
    // "2026-09-02 20" and the false PII finding raised sensitivity on every memory stored.
    var findings = protector.inspect("[2026-09-02 20:00:00] Melanie mentioned her spouse.");

    assertThat(findings).noneMatch(finding -> finding.type() == PiiType.PHONE);
  }

  @Test
  void realPhoneNumbersAreStillCaught() {
    assertThat(protector.inspect("Call me at +1 415 555 0192 tomorrow."))
        .anyMatch(finding -> finding.type() == PiiType.PHONE);
    assertThat(protector.inspect("Her number is 415-555-0192."))
        .anyMatch(finding -> finding.type() == PiiType.PHONE);
  }

  @Test
  void nonLuhnDigitRunsAreNotCreditCards() {
    assertThat(protector.inspect("Order number 1234 5678 9012 3456 7 shipped."))
        .noneMatch(finding -> finding.type() == PiiType.CREDIT_CARD);
  }
}
