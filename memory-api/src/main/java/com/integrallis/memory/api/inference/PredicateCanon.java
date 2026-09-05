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
package com.integrallis.memory.api.inference;

import java.util.List;
import java.util.Locale;

/**
 * Reduces a predicate to the key contradiction detection compares.
 *
 * <p>Entities were normalised from the start, because a claim is identified by {@code (subject,
 * predicate)} and those are compared literally. Predicates never were, and that is a correctness
 * hole rather than an untidiness: if one chunk yields {@code married} and the next {@code
 * married-to}, they are different keys, the later claim cannot supersede the earlier one, and both
 * survive as current beliefs that contradict each other.
 *
 * <p><b>Measured, not assumed.</b> Twenty-five chunks of the FactConsolidation conflict-resolution
 * sample, run through this project's own extraction prompt on 2026-09-05, produced <b>109 distinct
 * predicates</b>, of which 38 stems carried more than one spelling: {@code married} (10 uses),
 * {@code married-to} (6) and {@code is-married-to} are three keys for one relation. The rules below
 * collapse those 109 to 73.
 *
 * <p><b>What it deliberately does not do.</b> Only leading auxiliaries and the two purely
 * relational particles {@code -of} and {@code -to} are stripped. {@code -by}, {@code -in}, {@code
 * -at}, {@code -with} and {@code -for} are left alone because they mark genuinely different
 * relations — {@code founded-by} names an agent and {@code founded-in} names a place, and a
 * stem-based merge would silently fuse them into one claim that then supersedes itself. Verified on
 * the same sample: the 36 merges it makes contain no such fusion.
 *
 * <p>That leaves families morphology cannot safely resolve — {@code born} against {@code born-in},
 * {@code created} against {@code created-by} — where the bare participle is simply ambiguous about
 * direction. Those are attacked at the source, in the extraction instruction, rather than guessed
 * at here. A vocabulary would close the rest, and is the obvious next step if measurement says the
 * residue still costs recall.
 */
public final class PredicateCanon {

  // Longest first: "is-a-" must win over "is-" or the article survives.
  private static final List<String> LEADING =
      List.of(
          "is-a-", "was-a-", "is-an-", "was-an-", "is-", "was-", "were-", "are-", "has-", "have-",
          "had-");

  private static final List<String> TRAILING = List.of("-of", "-to");

  private PredicateCanon() {}

  /**
   * The canonical key for a predicate.
   *
   * @param predicate a predicate as written, in any casing or spacing
   * @return the key two claims must agree on for one to correct the other; blank in, blank out
   */
  public static String canonical(String predicate) {
    if (predicate == null) {
      return "";
    }
    var value = predicate.trim().toLowerCase(Locale.ROOT).replaceAll("\\s+", "-");
    // Repeated until nothing more applies: "is-director-of" needs both ends taken off.
    var changed = true;
    while (changed) {
      changed = false;
      for (var lead : LEADING) {
        // The guard keeps a predicate that *is* the affix from being erased to nothing.
        if (value.startsWith(lead) && value.length() > lead.length() + 2) {
          value = value.substring(lead.length());
          changed = true;
          break;
        }
      }
      for (var tail : TRAILING) {
        if (value.endsWith(tail) && value.length() > tail.length() + 2) {
          value = value.substring(0, value.length() - tail.length());
          changed = true;
          break;
        }
      }
    }
    return value;
  }
}
