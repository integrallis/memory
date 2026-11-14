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
package com.integrallis.memory.core.inference;

import com.integrallis.memory.api.inference.Intent;
import com.integrallis.memory.api.inference.IntentClassifier;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * A keyword-based heuristic intent classifier (#391). No model is loaded: the classification is a
 * set of regex rules over lower-cased text, running in microseconds. The rules are deliberately
 * simple so they are easy to audit and extend.
 *
 * <p>The rules are ordered by specificity: the first matching pattern wins.
 */
public final class HeuristicIntentClassifier implements IntentClassifier {

  /** Temporal patterns: questions about when or the order of events. */
  private static final List<Pattern> TEMPORAL =
      List.of(
          Pattern.compile(
              "\\b(when|what time|how long ago|last time|first time|on\\s+\\d|in\\s+\\d{4})"),
          Pattern.compile("\\b(happened|occurred|took place|was on|scheduled for)"));

  /** Entity patterns: questions about people, places, organisations. */
  private static final List<Pattern> ENTITY =
      List.of(
          Pattern.compile(
              "\\b(who founded|who is|who was|where is|where was|what company|which city)"),
          Pattern.compile("\\b(the founder of|the location of|the address of|belongs to)"));

  /** Preference patterns: how someone likes things done. */
  private static final List<Pattern> PREFERENCE =
      List.of(
          Pattern.compile(
              "\\b(prefers|likes to|wants to|would rather|favorite|favourite|dislikes)"),
          Pattern.compile("\\b(how does .+ prefer|what is .+ preferred|best way for)"));

  /** Session patterns: references to the current conversation context. */
  private static final List<Pattern> SESSION =
      List.of(
          Pattern.compile("\\b(earlier|just now|a moment ago|in this conversation|we said|i said)"),
          Pattern.compile("\\b(what did (we|i|you) say|remind me of)"));

  /** Contradiction patterns: checking whether something has changed. */
  private static final List<Pattern> CONTRADICTION =
      List.of(
          Pattern.compile(
              "\\b(did that change|has that changed|is that still true|no longer|now says)"),
          Pattern.compile("\\b(contradict|conflict with|opposite of|different from before)"));

  @Override
  public Intent classify(String query) {
    if (query == null || query.isBlank()) {
      return Intent.GENERAL;
    }
    var lower = query.toLowerCase(Locale.ROOT);
    if (matches(lower, TEMPORAL)) return Intent.TEMPORAL;
    if (matches(lower, CONTRADICTION)) return Intent.CONTRADICTION;
    if (matches(lower, SESSION)) return Intent.SESSION;
    if (matches(lower, ENTITY)) return Intent.ENTITY;
    if (matches(lower, PREFERENCE)) return Intent.PREFERENCE;
    return Intent.GENERAL;
  }

  private static boolean matches(String text, List<Pattern> patterns) {
    for (var p : patterns) {
      if (p.matcher(text).find()) {
        return true;
      }
    }
    return false;
  }
}
