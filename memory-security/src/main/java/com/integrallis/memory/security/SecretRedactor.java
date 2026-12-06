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
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Finds secrets in text and replaces each with a typed placeholder, {@code [REDACTED:<type>]}
 * (#463; owner decision: redact on write). Applied to a memory's content and to a conversation turn
 * before either is stored, so nothing a reader is served can carry the secret.
 *
 * <p>Pattern-based, on well-known shapes: AWS access key ids and named secret access keys, GitHub
 * tokens, Anthropic- and OpenAI-style {@code sk-} keys, PEM private key blocks, JWTs, and generic
 * high-entropy tokens. The generic rule fires only on a run of 32 or more token characters that
 * mixes upper case, lower case and digits and switches between them at least once every four
 * characters: random keys do, identifiers, paths, slugs, hex hashes and UUIDs do not. A low-entropy
 * password typed in prose is not detected. Where two findings overlap the longer wins, and on a tie
 * the more specific type (the order of {@link SecretType}).
 */
public final class SecretRedactor {

  /** What a finding is, and the label its placeholder carries. Most specific first. */
  public enum SecretType {
    PRIVATE_KEY("private-key"),
    AWS_ACCESS_KEY("aws-key"),
    AWS_SECRET_KEY("aws-secret-key"),
    GITHUB_TOKEN("github-token"),
    ANTHROPIC_KEY("anthropic-key"),
    OPENAI_KEY("openai-key"),
    JWT("jwt"),
    HIGH_ENTROPY("high-entropy-token");

    private final String label;

    SecretType(String label) {
      this.label = label;
    }

    /** The placeholder that replaces a secret of this type, e.g. {@code [REDACTED:aws-key]}. */
    public String placeholder() {
      return "[REDACTED:" + label + "]";
    }
  }

  /** One secret found in a text: its type and its span, end exclusive. */
  public record Finding(SecretType type, int start, int end) {}

  /** What redaction did to one text: the text to store and the secrets it replaced. */
  public record Redaction(String text, List<Finding> findings) {
    public Redaction {
      Objects.requireNonNull(text, "text");
      findings = List.copyOf(findings);
    }
  }

  private record Rule(SecretType type, Pattern pattern, int group) {}

  private static final String TOKEN = "A-Za-z0-9+/_=-";

  private static final List<Rule> RULES =
      List.of(
          // A PEM block, to its END line; unterminated (a truncated paste), to the end of the text.
          new Rule(
              SecretType.PRIVATE_KEY,
              Pattern.compile(
                  "-----BEGIN [A-Z0-9 ]*PRIVATE KEY(?: BLOCK)?-----"
                      + "(?:.*?-----END [A-Z0-9 ]*PRIVATE KEY(?: BLOCK)?-----|.*)",
                  Pattern.DOTALL),
              0),
          new Rule(
              SecretType.AWS_ACCESS_KEY,
              Pattern.compile(
                  "\\b(?:AKIA|ASIA|ABIA|ACCA|AGPA|AIDA|AROA|ANPA|ANVA|AIPA)[A-Z0-9]{16}\\b"),
              0),
          // A secret access key is 40 base64 characters with no prefix of its own, so it is found
          // by the name it is assigned to; an unnamed one is left to the high-entropy rule.
          new Rule(
              SecretType.AWS_SECRET_KEY,
              Pattern.compile(
                  "(?i)aws_?secret_?(?:access_?)?key[\"']?\\s{0,3}[:=]\\s{0,3}[\"']?"
                      + "([A-Za-z0-9/+]{40})(?![A-Za-z0-9/+])"),
              1),
          new Rule(
              SecretType.GITHUB_TOKEN,
              Pattern.compile(
                  "\\b(?:gh[pousr]_[A-Za-z0-9]{36,255}|github_pat_[A-Za-z0-9_]{22,255})"),
              0),
          new Rule(SecretType.ANTHROPIC_KEY, Pattern.compile("\\bsk-ant-[A-Za-z0-9_-]{20,}"), 0),
          // sk- then at least 16 key characters, one of them a digit: "sk-learn" is not a key.
          new Rule(
              SecretType.OPENAI_KEY,
              Pattern.compile(
                  "\\bsk-(?!ant-)(?=[A-Za-z0-9_-]{16,})(?=[A-Za-z_-]*[0-9])[A-Za-z0-9_-]+"),
              0),
          new Rule(
              SecretType.JWT,
              Pattern.compile("\\beyJ[A-Za-z0-9_-]{8,}\\.eyJ[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}"),
              0),
          new Rule(
              SecretType.HIGH_ENTROPY,
              Pattern.compile("(?<![" + TOKEN + "])[" + TOKEN + "]{32,}(?![" + TOKEN + "])"),
              0));

  /** Every secret found in {@code text}, in no particular order; overlaps included. */
  public List<Finding> inspect(String text) {
    Objects.requireNonNull(text, "text");
    var findings = new ArrayList<Finding>();
    for (var rule : RULES) {
      var matcher = rule.pattern().matcher(text);
      while (matcher.find()) {
        var start = matcher.start(rule.group());
        var end = matcher.end(rule.group());
        if (rule.type() == SecretType.HIGH_ENTROPY && !looksRandom(text, start, end)) {
          continue;
        }
        findings.add(new Finding(rule.type(), start, end));
      }
    }
    return findings;
  }

  /** {@code text} with every secret replaced by its placeholder, and the secrets replaced. */
  public Redaction redact(String text) {
    var findings = inspect(text);
    if (findings.isEmpty()) {
      return new Redaction(text, List.of());
    }
    var ordered =
        findings.stream()
            .sorted(
                Comparator.comparingInt(Finding::start)
                    .thenComparing(Comparator.comparingInt(Finding::end).reversed())
                    .thenComparing(Finding::type))
            .toList();
    var out = new StringBuilder(text.length());
    var replaced = new ArrayList<Finding>();
    var position = 0;
    for (var finding : ordered) {
      if (finding.start() < position) {
        continue; // inside a secret already replaced
      }
      out.append(text, position, finding.start()).append(finding.type().placeholder());
      replaced.add(finding);
      position = finding.end();
    }
    out.append(text, position, text.length());
    return new Redaction(out.toString(), List.copyOf(replaced));
  }

  /**
   * Whether a run of token characters reads as a random key rather than a word, an identifier, a
   * path or a hash: upper case, lower case and digits all present, and a change between them at
   * least once every four characters (separators such as {@code /} and {@code -} are skipped).
   */
  static boolean looksRandom(CharSequence text, int start, int end) {
    boolean upper = false;
    boolean lower = false;
    boolean digit = false;
    var changes = 0;
    var previous = -1;
    for (var i = start; i < end; i++) {
      var c = text.charAt(i);
      int kind;
      if (c >= 'A' && c <= 'Z') {
        upper = true;
        kind = 0;
      } else if (c >= 'a' && c <= 'z') {
        lower = true;
        kind = 1;
      } else if (c >= '0' && c <= '9') {
        digit = true;
        kind = 2;
      } else {
        continue; // a separator: a path's slashes or a slug's hyphens are not randomness
      }
      if (previous >= 0 && kind != previous) {
        changes++;
      }
      previous = kind;
    }
    return upper && lower && digit && changes * 4 >= end - start;
  }
}
