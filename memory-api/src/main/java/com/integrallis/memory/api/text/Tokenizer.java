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
package com.integrallis.memory.api.text;

import java.text.BreakIterator;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Splits text into the terms a lexical index matches on.
 *
 * <p>This is <em>word</em> tokenization, for keyword retrieval. It is not the subword tokenization
 * an embedding model performs — BPE, WordPiece, SentencePiece — which is a property of a particular
 * model and belongs with it. The two are not interchangeable in either direction: model
 * vocabularies split words into fragments that mean nothing to a keyword index, and index terms do
 * not match a model's vocabulary.
 *
 * <p>The default follows <a href="https://unicode.org/reports/tr29/">Unicode UAX #29</a>, the
 * standard for word boundaries, via the JDK's {@link BreakIterator} — no dependency required. A
 * richer implementation (stemming, stop-words, synonyms, or ICU segmentation for languages the JDK
 * handles poorly) plugs in here rather than replacing the index.
 */
@FunctionalInterface
public interface Tokenizer {

  /** The terms in {@code text}, in order, already normalised for matching. */
  List<String> tokenize(String text);

  /**
   * Unicode-standard word segmentation, lowercased.
   *
   * <p>Handles what naive splitting on non-alphanumerics gets wrong: decimals stay whole ({@code
   * 3.14}, not {@code 3} and {@code 14}), contractions stay whole ({@code don't}), and Japanese is
   * segmented rather than run together.
   *
   * <p><b>Known limitation:</b> Chinese is not segmented — the JDK has no dictionary for it, so a
   * Chinese sentence becomes a single term and only matches an identical query. Languages written
   * without spaces need a dictionary-based segmenter (ICU) or character bigrams; both belong in an
   * implementation of this interface rather than in the default.
   */
  static Tokenizer standard() {
    return standard(Locale.ROOT);
  }

  /** Unicode-standard word segmentation for a specific locale. */
  static Tokenizer standard(Locale locale) {
    Objects.requireNonNull(locale, "locale");
    return text -> {
      Objects.requireNonNull(text, "text");
      var terms = new ArrayList<String>();
      var boundaries = BreakIterator.getWordInstance(locale);
      boundaries.setText(text);
      var start = boundaries.first();
      for (var end = boundaries.next();
          end != BreakIterator.DONE;
          start = end, end = boundaries.next()) {
        var candidate = text.substring(start, end);
        // BreakIterator emits whitespace and punctuation runs as their own segments; a term is a
        // segment containing at least one letter or digit.
        if (candidate.codePoints().anyMatch(Character::isLetterOrDigit)) {
          terms.add(candidate.toLowerCase(locale));
        }
      }
      return List.copyOf(terms);
    };
  }
}
