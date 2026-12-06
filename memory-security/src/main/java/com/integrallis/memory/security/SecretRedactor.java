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
 * (#463; owner decision: redact on write). Applied to a memory's content and metadata and to a
 * conversation turn before either is stored, so nothing a reader is served can carry the secret.
 *
 * <p>Pattern-based, on well-known shapes: AWS access key ids and named secret access keys, GitHub
 * tokens, Anthropic keys ({@code sk-ant-} plus 32 or more), OpenAI keys ({@code sk-proj-}, {@code
 * sk-svcacct-}, {@code sk-admin-}, or {@code sk-} plus 32 or more base62), Stripe-style live and
 * test keys, PEM private key blocks, JWTs, and generic high-entropy tokens.
 *
 * <p>The generic rule (review of #591) takes a run of 40 to 128 token characters, outside a {@code
 * data:} URI and an {@code sha256-}/{@code sha384-}/{@code sha512-} integrity hash, that mixes
 * upper case, lower case and digits, whose characters carry at least {@value #MIN_ENTROPY} bits
 * each (Shannon), whose runs of one character class average under {@value #MAX_MEAN_RUN}
 * characters, and less than half of which sits in word-like runs (a capital and two lower-case
 * letters, or three lower-case letters). A random base62 key averages about 1.6 characters per
 * class run and nearly 5 bits per character at 40 characters; a camel- or pascal-case identifier,
 * digits or not, is made of words. Under 40 characters, playlist ids and wallet addresses (34) are
 * left alone; over 128, long base64 text is. A low-entropy password typed in prose, and a
 * lower-case hex key, are not detected. Where two findings overlap the longer wins, and on a tie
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
    STRIPE_KEY("stripe-key"),
    SLACK_TOKEN("slack-token"),
    GOOGLE_API_KEY("google-api-key"),
    HUGGINGFACE_TOKEN("huggingface-token"),
    GITLAB_TOKEN("gitlab-token"),
    NPM_TOKEN("npm-token"),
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
          new Rule(SecretType.ANTHROPIC_KEY, Pattern.compile("\\bsk-ant-[A-Za-z0-9_-]{32,}"), 0),
          // The project/service-account/admin shapes, or the legacy sk- plus 32+ base62; never any
          // sk- plus digits ("sk-2024-12-06-release" is a name).
          new Rule(
              SecretType.OPENAI_KEY,
              Pattern.compile(
                  "\\bsk-(?:(?:proj|svcacct|admin)-[A-Za-z0-9_-]{20,}"
                      + "|[A-Za-z0-9]{32,}(?![A-Za-z0-9_-]))"),
              0),
          // sk_live_/sk-live-, rk_test_ and the like, with a digit in the key.
          new Rule(
              SecretType.STRIPE_KEY,
              Pattern.compile("\\b[sr]k[-_](?:live|test)[-_](?=[A-Za-z]*[0-9])[A-Za-z0-9]{10,}"),
              0),
          // Slack bot, user, app, refresh and legacy tokens (review of #591, round 2).
          new Rule(SecretType.SLACK_TOKEN, Pattern.compile("\\bxox[abposr]-[A-Za-z0-9-]{10,}"), 0),
          new Rule(
              SecretType.GOOGLE_API_KEY,
              Pattern.compile("\\bAIza[0-9A-Za-z_-]{35}(?![0-9A-Za-z_-])"),
              0),
          new Rule(SecretType.HUGGINGFACE_TOKEN, Pattern.compile("\\bhf_[A-Za-z0-9]{30,}"), 0),
          new Rule(SecretType.GITLAB_TOKEN, Pattern.compile("\\bglpat-[A-Za-z0-9_-]{20,}"), 0),
          new Rule(
              SecretType.NPM_TOKEN, Pattern.compile("\\bnpm_[A-Za-z0-9]{36}(?![A-Za-z0-9])"), 0),
          new Rule(
              SecretType.JWT,
              Pattern.compile("\\beyJ[A-Za-z0-9_-]{8,}\\.eyJ[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}"),
              0),
          new Rule(
              SecretType.HIGH_ENTROPY,
              Pattern.compile("(?<![" + TOKEN + "])[" + TOKEN + "]{40,}(?![" + TOKEN + "])"),
              0));

  /** Spans the generic rule never fires inside: data URIs and SRI integrity hashes. */
  private static final Pattern NOT_SECRETS =
      Pattern.compile(
          "data:[^\\s,;]*(?:;[^\\s,;]*)*;base64,[A-Za-z0-9+/=]*"
              + "|\\bsha(?:256|384|512)-[A-Za-z0-9+/=]+");

  static final double MIN_ENTROPY = 4.0;
  static final double MAX_MEAN_RUN = 2.5;
  static final int MAX_TOKEN = 128;
  static final int MIN_TOKEN = 40;

  /** The share of printable bytes at which decoded base64 is taken for text. */
  static final double MIN_PRINTABLE = 0.9;

  /** Every secret found in {@code text}, in no particular order; overlaps included. */
  public List<Finding> inspect(String text) {
    Objects.requireNonNull(text, "text");
    var findings = new ArrayList<Finding>();
    List<int[]> excluded = null;
    for (var rule : RULES) {
      var matcher = rule.pattern().matcher(text);
      while (matcher.find()) {
        var start = matcher.start(rule.group());
        var end = matcher.end(rule.group());
        if (rule.type() == SecretType.HIGH_ENTROPY) {
          if (excluded == null) {
            excluded = new ArrayList<>();
            var spans = NOT_SECRETS.matcher(text);
            while (spans.find()) {
              excluded.add(new int[] {spans.start(), spans.end()});
            }
          }
          // The token characters include = and /, so a key merges with the name or the path
          // before it (api_key=..., .../services/T0/B0/...). Each segment between them is tried
          // first; the whole run only when no segment is a key, for a base64 key holding a /.
          var segmentFound = false;
          var from = start;
          for (var i = start; i <= end; i++) {
            if (i == end || text.charAt(i) == '=' || text.charAt(i) == '/') {
              if (i - from >= MIN_TOKEN && isGenericSecret(text, from, i, excluded)) {
                // A base64 key's own padding goes with it.
                var to = i;
                while (to < end && text.charAt(to) == '=') {
                  to++;
                }
                findings.add(new Finding(rule.type(), from, to == end ? end : i));
                segmentFound = true;
              }
              from = i + 1;
            }
          }
          if (!segmentFound && isGenericSecret(text, start, end, excluded)) {
            findings.add(new Finding(rule.type(), start, end));
          }
          continue;
        }
        findings.add(new Finding(rule.type(), start, end));
      }
    }
    return findings;
  }

  private static boolean isGenericSecret(
      CharSequence text, int start, int end, List<int[]> excluded) {
    return looksRandom(text, start, end)
        && !overlaps(excluded, start, end)
        && !decodesToText(text, start, end);
  }

  /**
   * Whether the span is base64 or base64url that decodes to mostly printable ASCII (review of #591,
   * round 2): encoded text, such as a GraphQL relay id or an encoded sentence, not a key. Random
   * key material decodes to bytes of which only about 37% are printable.
   */
  static boolean decodesToText(CharSequence text, int start, int end) {
    var body = text.subSequence(start, end).toString();
    var unpadded = body.replaceAll("=+$", "");
    if (unpadded.isEmpty() || unpadded.indexOf('=') >= 0 || unpadded.length() % 4 == 1) {
      return false;
    }
    var urlSafe = unpadded.indexOf('-') >= 0 || unpadded.indexOf('_') >= 0;
    if (urlSafe && (unpadded.indexOf('+') >= 0 || unpadded.indexOf('/') >= 0)) {
      return false;
    }
    byte[] decoded;
    try {
      decoded =
          (urlSafe ? java.util.Base64.getUrlDecoder() : java.util.Base64.getDecoder())
              .decode(unpadded + "==".substring(0, (4 - unpadded.length() % 4) % 4));
    } catch (IllegalArgumentException notBase64) {
      return false;
    }
    if (decoded.length == 0) {
      return false;
    }
    var printable = 0;
    for (var b : decoded) {
      if ((b >= 0x20 && b <= 0x7e) || b == '\n' || b == '\r' || b == '\t') {
        printable++;
      }
    }
    return printable >= decoded.length * MIN_PRINTABLE;
  }

  private static boolean overlaps(List<int[]> spans, int start, int end) {
    for (var span : spans) {
      if (start < span[1] && span[0] < end) {
        return true;
      }
    }
    return false;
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
   * Whether a run of token characters reads as a random key rather than an identifier, a path, an
   * encoded blob or a hash; see the class description for each condition.
   */
  static boolean looksRandom(CharSequence text, int start, int end) {
    var length = end - start;
    if (length > MAX_TOKEN) {
      return false;
    }
    boolean upper = false;
    boolean lower = false;
    boolean digit = false;
    var counts = new java.util.HashMap<Character, Integer>();
    var runs = 0;
    var classChars = 0;
    var wordChars = 0;
    var previous = -1;
    var runStart = start;
    for (var i = start; i <= end; i++) {
      var kind = i == end ? 4 : kindOf(text.charAt(i));
      if (i < end) {
        counts.merge(text.charAt(i), 1, Integer::sum);
        upper |= kind == 0;
        lower |= kind == 1;
        digit |= kind == 2;
      }
      // A run of one class ends at a change of class or at a separator.
      if (previous >= 0 && previous != 3 && kind != previous) {
        var run = i - runStart;
        runs++;
        classChars += run;
        if (previous == 1) {
          var capitalised = runStart > start && kindOf(text.charAt(runStart - 1)) == 0;
          if (run >= 3 || (capitalised && run >= 2)) {
            wordChars += run + (capitalised ? 1 : 0);
          }
        }
      }
      if (kind != previous) {
        runStart = i;
      }
      previous = kind;
    }
    if (!(upper && lower && digit) || runs == 0) {
      return false;
    }
    var entropy = 0.0;
    for (var count : counts.values()) {
      var p = (double) count / length;
      entropy -= p * (Math.log(p) / Math.log(2));
    }
    return entropy >= MIN_ENTROPY
        && (double) classChars / runs < MAX_MEAN_RUN
        && wordChars * 2 < classChars;
  }

  /** Upper case 0, lower case 1, digit 2, anything else (a separator) 3. */
  private static int kindOf(char c) {
    if (c >= 'A' && c <= 'Z') {
      return 0;
    }
    if (c >= 'a' && c <= 'z') {
      return 1;
    }
    return c >= '0' && c <= '9' ? 2 : 3;
  }
}
