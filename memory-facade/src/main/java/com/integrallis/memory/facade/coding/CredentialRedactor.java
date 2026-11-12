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
package com.integrallis.memory.facade.coding;

import java.util.List;
import java.util.regex.Pattern;

/**
 * Redacts sensitive strings from text before they are surfaced to a model (#74).
 *
 * <p>Patterns are heuristic: they match common credential shapes without requiring a parser for
 * every format. A redacted string is replaced with {@code [REDACTED]}, and the original length is
 * preserved so line offsets stay stable.
 */
public final class CredentialRedactor {

  private static final List<Pattern> PATTERNS =
      List.of(
          // API keys, bearer tokens, authorization headers
          Pattern.compile(
              "(?i)(api[_-]?key|apikey|token|access[_-]?token|auth[_-]?token|bearer"
                  + "|session[_-]?id|password|secret|client[_-]?secret|private[_-]?key)\\s*[=:]\\s*\\S+",
              Pattern.CASE_INSENSITIVE),
          // Hex-looking secrets (32+ hex chars, word boundary)
          Pattern.compile("\\b[a-f0-9]{32,}\\b", Pattern.CASE_INSENSITIVE),
          // AWS-style access key IDs
          Pattern.compile("\\bAKIA[0-9A-Z]{16}\\b"),
          // Generic base64-looking long tokens (40+ chars)
          Pattern.compile("\\b[A-Za-z0-9+/]{40,}=?=?\\b"));

  /**
   * Replaces any matched pattern with asterisks.
   *
   * @param text the text to scan
   * @return the text with credentials replaced by asterisks
   */
  public static String redact(String text) {
    if (text == null || text.isEmpty()) {
      return text;
    }
    var result = text;
    for (var pattern : PATTERNS) {
      var matcher = pattern.matcher(result);
      var sb = new StringBuilder();
      while (matcher.find()) {
        var replacement = repeat('*', matcher.end() - matcher.start());
        matcher.appendReplacement(sb, replacement);
      }
      matcher.appendTail(sb);
      result = sb.toString();
    }
    return result;
  }

  /**
   * Returns {@code true} if any pattern matches in the text.
   *
   * @param text the text to scan
   * @return true if a credential-like pattern is found
   */
  public static boolean mightContainCredential(String text) {
    if (text == null || text.isEmpty()) {
      return false;
    }
    for (var pattern : PATTERNS) {
      if (pattern.matcher(text).find()) {
        return true;
      }
    }
    return false;
  }

  private static String repeat(char c, int count) {
    var sb = new StringBuilder(count);
    for (int i = 0; i < count; i++) {
      sb.append(c);
    }
    return sb.toString();
  }

  private CredentialRedactor() {}
}
