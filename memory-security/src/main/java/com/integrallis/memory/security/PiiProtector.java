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

import java.util.List;

/**
 * Finds and removes personally identifying information in memory content.
 *
 * <p>An SPI: the default is pattern-based, and deployments needing better recall plug in an NER
 * model or a vendor service without the engine changing. Findings name what was found and where, so
 * callers can annotate, redact, or refuse.
 */
public interface PiiProtector {

  /** One occurrence of PII in a text. */
  record Finding(PiiType type, int start, int end) {}

  /** Categories the default protector recognises; implementations may find more. */
  enum PiiType {
    EMAIL,
    PHONE,
    CREDIT_CARD,
    IBAN,
    NATIONAL_ID,
    IP_ADDRESS
  }

  List<Finding> inspect(String text);

  /** The text with every finding replaced by its type marker, e.g. {@code [EMAIL]}. */
  default String redact(String text) {
    var findings = inspect(text);
    if (findings.isEmpty()) {
      return text;
    }
    var out = new StringBuilder();
    var position = 0;
    // Longest match first at each position, so a specific finding (a card number) beats a
    // greedy one (a phone-shaped digit run) covering the same span; on a full tie the earlier
    // pattern in the protector's order wins, which is its specificity order.
    for (var finding :
        findings.stream()
            .sorted(
                java.util.Comparator.comparingInt(Finding::start)
                    .thenComparing(java.util.Comparator.comparingInt(Finding::end).reversed()))
            .toList()) {
      if (finding.start() < position) {
        continue; // overlapping finding already covered
      }
      out.append(text, position, finding.start());
      out.append('[').append(finding.type().name()).append(']');
      position = finding.end();
    }
    out.append(text, position, text.length());
    return out.toString();
  }
}
