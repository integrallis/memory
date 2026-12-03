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

  private static final String MONTH =
      "(jan(uary)?|feb(ruary)?|mar(ch)?|apr(il)?|june?|july?|aug(ust)?|sep(t(ember)?)?"
          + "|oct(ober)?|nov(ember)?|dec(ember)?)";

  /**
   * Temporal patterns, a deliberately minimal set (PR #451 final check). TEMPORAL skips the
   * reranker, and every broader rule tried lost to a new ordinary phrasing ("what happened in the
   * stack trace", "after 2000 entries", "when should I"), so the gate skips only on "when
   * did/was/were", "how long ago", an ISO date or an explicit calendar date ("on 3 March", "3 March
   * 2024", "March 3"). Everything else reranks, plainly temporal questions included: a missed skip
   * costs a rerank, a false one loses it.
   */
  private static final List<Pattern> TEMPORAL =
      List.of(
          Pattern.compile("\\bwhen\\s+(did|was|were)\\b"),
          Pattern.compile("\\bhow\\s+long\\s+ago\\b"),
          Pattern.compile("\\b\\d{4}-\\d{2}-\\d{2}\\b"),
          Pattern.compile("\\b\\d{1,2}(st|nd|rd|th)?\\s+" + MONTH + "\\b"),
          Pattern.compile("\\b" + MONTH + "\\s+\\d{1,2}(st|nd|rd|th)?\\b"));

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

  /**
   * Contradiction patterns, a deliberately minimal set (PR #451 final check): "is that still true"
   * and "does this contradict". "Did this change" also reads "which files did this change", "no
   * longer" reads "no longer maintained", "conflict with" reads "merge conflict with main"; they
   * and everything else rerank.
   */
  private static final List<Pattern> CONTRADICTION =
      List.of(
          Pattern.compile("\\bis\\s+(that|this|it)\\s+still\\s+true\\b"),
          Pattern.compile("\\b(does|did|do)\\s+(this|that|it)\\s+contradict\\b"));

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
