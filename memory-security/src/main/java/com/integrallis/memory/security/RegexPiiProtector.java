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
 *
 * <p><b>Operational text is not PII</b> (#462). A finding raises a record to {@code CONFIDENTIAL}
 * under the default handling, which agent principals cannot read, so a false positive hides the
 * record from every agent. The phone and IP patterns therefore reject the shapes operational facts
 * carry, pinned by a labelled corpus ({@code RegexPiiCorpusTest}):
 *
 * <ul>
 *   <li>A phone candidate is a run of 7 to 15 digits (E.164's maximum) not embedded in a longer
 *       token. Dates, year ranges, versions and semver, decimals, digit groups of three (thousands)
 *       and any dotted run other than the North American {@code 415.555.0192} are refused.
 *   <li>An IP address is PII when it is a public IPv4 address, which can identify a subscriber's
 *       connection. Private (RFC 1918), loopback, link-local, carrier-grade NAT, documentation (RFC
 *       5737), benchmarking, multicast and reserved addresses identify infrastructure, not people,
 *       and are not flagged; nor is a dotted quad written as a version ({@code version 1.2.3.4}).
 * </ul>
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
            "(?<![0-9.])(?:(?:25[0-5]|2[0-4][0-9]|1?[0-9]{1,2})\\.){3}(?:25[0-5]|2[0-4][0-9]|1?[0-9]{1,2})(?![0-9]|\\.[0-9])"));
    // Last on purpose: the phone pattern is greedy over digit runs and would otherwise claim
    // card numbers and ids that the more specific patterns above already explain. Not inside a
    // longer token (a ticket id, a dotted version, a host:port), and not followed by more of one.
    PATTERNS.put(
        PiiType.PHONE,
        Pattern.compile("(?<![\\w.:/+-])[+(]?[0-9][0-9 ().-]{5,}[0-9](?![\\w:/]|[.-][0-9])"));
  }

  @Override
  public List<Finding> inspect(String text) {
    var findings = new ArrayList<Finding>();
    for (var entry : PATTERNS.entrySet()) {
      var matcher = entry.getValue().matcher(text);
      while (matcher.find()) {
        var candidate = matcher.group();
        var keep =
            switch (entry.getKey()) {
              case CREDIT_CARD -> luhnValid(candidate);
              case PHONE -> isPhone(candidate);
              case IP_ADDRESS ->
                  isPublicAddress(candidate) && !writtenAsVersion(text, matcher.start());
              default -> true;
            };
        if (keep) {
          findings.add(new Finding(entry.getKey(), matcher.start(), matcher.end()));
        }
      }
    }
    return List.copyOf(findings);
  }

  private static final Pattern ISO_DATE = Pattern.compile("[0-9]{4}-[0-9]{2}-[0-9]{2}");
  private static final Pattern DATE = Pattern.compile("[0-9]{1,4}[./-][0-9]{1,2}[./-][0-9]{1,4}");
  private static final Pattern YEAR_RANGE = Pattern.compile("(?:19|20)[0-9]{2}-(?:19|20)[0-9]{2}");
  private static final Pattern NANP_DOTTED = Pattern.compile("[0-9]{3}\\.[0-9]{3}\\.[0-9]{4}");
  private static final Pattern THOUSANDS = Pattern.compile("[0-9]{1,3}(?: [0-9]{3})+");
  private static final Pattern VERSION_WORD =
      Pattern.compile("(?i)(?:\\bv|\\bver\\.?|\\bversion|\\brelease|\\bbuild)\\s*$");

  /**
   * Whether a phone-shaped candidate is a phone number rather than a date, a version, an amount or
   * an id. The rules are the corpus's boundaries, each a shape operational text was measured to
   * carry (#462); the timestamp rule came first, found live when benchmark drivers' {@code
   * [2026-09-02 20:00:00]} prefixes came back PII-flagged.
   */
  static boolean isPhone(String candidate) {
    var digits = candidate.chars().filter(Character::isDigit).count();
    var international = candidate.startsWith("+");
    if (digits < (international ? 8 : 7) || digits > 15) {
      return false;
    }
    if (ISO_DATE.matcher(candidate).find()
        || DATE.matcher(candidate).matches()
        || YEAR_RANGE.matcher(candidate).matches()) {
      return false;
    }
    if (candidate.indexOf('.') >= 0 && !NANP_DOTTED.matcher(candidate).matches()) {
      return false;
    }
    if (!international && THOUSANDS.matcher(candidate).matches()) {
      return false;
    }
    var opened = candidate.chars().filter(c -> c == '(').count();
    var closed = candidate.chars().filter(c -> c == ')').count();
    if (opened != closed) {
      return false;
    }
    // A bare run of digits is a phone only at a national number's length or more.
    var separated = candidate.chars().anyMatch(c -> !Character.isDigit(c) && c != '+');
    return separated || digits >= 10;
  }

  /** Whether a dotted quad is a public IPv4 address, the only kind that can identify a person. */
  static boolean isPublicAddress(String candidate) {
    var octets =
        java.util.Arrays.stream(candidate.split("\\.")).mapToInt(Integer::parseInt).toArray();
    var a = octets[0];
    var b = octets[1];
    var c = octets[2];
    return !(a == 0
        || a == 10
        || a == 127
        || a >= 224
        || (a == 100 && b >= 64 && b <= 127)
        || (a == 169 && b == 254)
        || (a == 172 && b >= 16 && b <= 31)
        || (a == 192 && b == 168)
        || (a == 192 && b == 0 && (c == 0 || c == 2))
        || (a == 198 && (b == 18 || b == 19))
        || (a == 198 && b == 51 && c == 100)
        || (a == 203 && b == 0 && c == 113));
  }

  /** {@code version 1.2.3.4}, {@code v1.2.3.4}, {@code build 1.2.3.4}: a version, not a host. */
  private static boolean writtenAsVersion(String text, int start) {
    return VERSION_WORD.matcher(text.substring(Math.max(0, start - 12), start)).find();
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
