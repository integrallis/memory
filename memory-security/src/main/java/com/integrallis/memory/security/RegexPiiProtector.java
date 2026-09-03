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

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Pattern-based PII detection: the floor, not the ceiling.
 *
 * <p>Patterns catch well-formed identifiers — addresses, card numbers, national-id shapes — and
 * miss anything conversationally phrased. That is the honest limit of regexes, stated here so
 * nobody mistakes this default for a compliance guarantee; deployments under real obligations plug
 * an NER-grade protector into the same SPI. Card numbers are additionally Luhn-checked so that
 * arbitrary sixteen-digit strings are not flagged.
 */
public final class RegexPiiProtector implements PiiProtector {

  private static final Map<PiiType, Pattern> PATTERNS = new LinkedHashMap<>();

  static {
    PATTERNS.put(PiiType.EMAIL, Pattern.compile("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}"));
    PATTERNS.put(PiiType.CREDIT_CARD, Pattern.compile("\\b(?:[0-9][ -]?){13,19}\\b"));
    PATTERNS.put(PiiType.IBAN, Pattern.compile("\\b[A-Z]{2}[0-9]{2}[A-Z0-9]{11,30}\\b"));
    PATTERNS.put(PiiType.NATIONAL_ID, Pattern.compile("\\b[0-9]{3}-[0-9]{2}-[0-9]{4}\\b"));
    PATTERNS.put(
        PiiType.IP_ADDRESS,
        Pattern.compile(
            "\\b(?:(?:25[0-5]|2[0-4][0-9]|1?[0-9]{1,2})\\.){3}(?:25[0-5]|2[0-4][0-9]|1?[0-9]{1,2})\\b"));
    // Last on purpose: the phone pattern is greedy over digit runs and would otherwise claim
    // card numbers and ids that the more specific patterns above already explain.
    PATTERNS.put(PiiType.PHONE, Pattern.compile("\\+?[0-9][0-9 ().-]{7,}[0-9]"));
  }

  @Override
  public List<Finding> inspect(String text) {
    var findings = new ArrayList<Finding>();
    for (var entry : PATTERNS.entrySet()) {
      var matcher = entry.getValue().matcher(text);
      while (matcher.find()) {
        if (entry.getKey() == PiiType.CREDIT_CARD && !luhnValid(matcher.group())) {
          continue;
        }
        if (entry.getKey() == PiiType.PHONE && looksLikeTimestamp(matcher.group())) {
          continue;
        }
        findings.add(new Finding(entry.getKey(), matcher.start(), matcher.end()));
      }
    }
    return List.copyOf(findings);
  }

  private static final Pattern ISO_DATE = Pattern.compile("[0-9]{4}-[0-9]{2}-[0-9]{2}");

  /**
   * Rejects phone candidates that are actually timestamps: the greedy phone pattern happily eats
   * "2026-09-02 20" out of a bracketed log prefix, and benchmark drivers prefix every stored memory
   * with exactly that — found live when the very first stored memory came back PII-flagged. A digit
   * run containing an ISO date is a date, not a phone number.
   */
  private static boolean looksLikeTimestamp(String candidate) {
    return ISO_DATE.matcher(candidate).find();
  }

  /** Rejects digit runs that merely look like card numbers. */
  private static boolean luhnValid(String candidate) {
    var digits = candidate.replaceAll("[^0-9]", "");
    if (digits.length() < 13 || digits.length() > 19) {
      return false;
    }
    var sum = 0;
    var doubling = false;
    for (var i = digits.length() - 1; i >= 0; i--) {
      var digit = digits.charAt(i) - '0';
      if (doubling) {
        digit *= 2;
        if (digit > 9) {
          digit -= 9;
        }
      }
      sum += digit;
      doubling = !doubling;
    }
    return sum % 10 == 0;
  }
}
