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
package com.integrallis.memory.server;

import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Text from a hosted endpoint, made safe to put in an exception or a log. Keys are never printed,
 * not even partially, and a refused call's body can carry the key: a masked tail ({@code
 * sk-****abcd}), a masked prefix and tail, the whole key, an echoed {@code Bearer <key>} header.
 *
 * <p>Replaced by {@value #REDACTED}: {@code sk-} keys and masks, {@code Bearer} tokens, the
 * configured key, and every fragment of four or more characters of its last eight characters (and
 * of its first eight when it has no {@code sk-} prefix, which the {@code sk-} pattern already
 * covers). A local proxy's routing token ({@code local-cr-<scope>}, sent as {@code Bearer
 * local-cr-...} by {@code RecordedCantorModel}) is redacted by its format as well, with or without
 * the {@code Bearer} in front of it. The harness applies the same rule ({@code
 * memory-bench/harness/model_ids.py}, {@code redact}).
 */
public final class KeyRedaction {

  /** What a redacted span reads as. */
  public static final String REDACTED = "[redacted]";

  private static final Pattern SECRET_KEY = Pattern.compile("(?<![A-Za-z0-9])sk-[A-Za-z0-9_*\\-]+");

  /**
   * The local proxy's routing token: {@code local-cr-} and the scope that {@code
   * RecordedCantorModel} accepts, masks included.
   */
  private static final Pattern ROUTING_TOKEN =
      Pattern.compile("(?<![A-Za-z0-9])local-cr-[A-Za-z0-9*][A-Za-z0-9*._:-]*");

  private static final Pattern BEARER =
      Pattern.compile("(?i)\\b(Bearer\\s+)(?!\\[redacted\\])[^\\s'\",;}\\]]+");
  private static final int WINDOW = 4;
  private static final int EDGE = 8;

  private KeyRedaction() {}

  /**
   * {@code text} with every trace of {@code key}, of any vendor-shaped key and of any local proxy
   * routing token removed. Idempotent.
   *
   * @param text what an endpoint answered, or any message built from it; {@code null} reads as
   *     {@code "null"}
   * @param key the key the caller sent, or {@code null} when none is configured
   * @return the text, safe to throw or log
   */
  public static String redact(String text, String key) {
    var out = String.valueOf(text);
    if (key != null && key.strip().length() >= WINDOW) {
      out = keyPattern(key.strip()).matcher(out).replaceAll(Matcher.quoteReplacement(REDACTED));
    }
    out = SECRET_KEY.matcher(out).replaceAll(Matcher.quoteReplacement(REDACTED));
    out = ROUTING_TOKEN.matcher(out).replaceAll(Matcher.quoteReplacement(REDACTED));
    return BEARER.matcher(out).replaceAll("$1" + Matcher.quoteReplacement(REDACTED));
  }

  private static Pattern keyPattern(String key) {
    var parts = new LinkedHashSet<String>();
    parts.add(key);
    if (key.length() >= 3 * WINDOW) {
      var tail = key.substring(key.length() - EDGE);
      addFragments(parts, tail);
      if (!key.startsWith("sk-")) {
        addFragments(parts, key.substring(0, EDGE));
      }
    }
    return Pattern.compile(
        parts.stream()
            .sorted(Comparator.comparingInt(String::length).reversed())
            .map(Pattern::quote)
            .collect(Collectors.joining("|")));
  }

  private static void addFragments(LinkedHashSet<String> parts, String edge) {
    for (var size = WINDOW; size <= edge.length(); size++) {
      for (var i = 0; i + size <= edge.length(); i++) {
        parts.add(edge.substring(i, i + size));
      }
    }
  }
}
