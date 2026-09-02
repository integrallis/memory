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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import java.util.List;
import java.util.Locale;
import org.junit.jupiter.api.Test;

/** Specification for the standard {@link Tokenizer}, which follows Unicode UAX #29. */
class TokenizerTest {

  private final Tokenizer tokenizer = Tokenizer.standard();

  @Test
  void splitsOnWhitespaceAndPunctuation() {
    assertThat(tokenizer.tokenize("refund policy, applied."))
        .containsExactly("refund", "policy", "applied");
  }

  @Test
  void lowercasesTerms() {
    assertThat(tokenizer.tokenize("Refund POLICY")).containsExactly("refund", "policy");
  }

  @Test
  void keepsDecimalNumbersWhole() {
    // Naive splitting on non-alphanumerics yields "3" and "14", which matches neither.
    assertThat(tokenizer.tokenize("pi is 3.14")).contains("3.14");
  }

  @Test
  void keepsContractionsWhole() {
    assertThat(tokenizer.tokenize("don't")).containsExactly("don't");
  }

  @Test
  void splitsHyphenatedIdentifiersIntoTheirParts() {
    // A hyphen is a word boundary, so a code is findable by either half.
    assertThat(tokenizer.tokenize("SKU-99042")).containsExactly("sku", "99042");
  }

  @Test
  void segmentsJapaneseRatherThanRunningItTogether() {
    assertThat(tokenizer.tokenize("日本語のテキスト")).hasSizeGreaterThan(1);
  }

  @Test
  void chineseIsNotSegmented_aKnownLimitationOfTheDefault() {
    // Documented rather than hidden: the JDK has no Chinese dictionary, so this is one term and
    // only matches an identical query. A dictionary-based Tokenizer is the remedy.
    assertThat(tokenizer.tokenize("中文句子测试")).hasSize(1);
  }

  @Test
  void discardsSegmentsWithNoLetterOrDigit() {
    assertThat(tokenizer.tokenize("  ...  !!  ")).isEmpty();
  }

  @Test
  void emptyTextYieldsNoTerms() {
    assertThat(tokenizer.tokenize("")).isEmpty();
  }

  @Test
  void preservesTermOrder() {
    assertThat(tokenizer.tokenize("alpha beta gamma")).isEqualTo(List.of("alpha", "beta", "gamma"));
  }

  @Test
  void handlesTextEndingInATerm() {
    assertThat(tokenizer.tokenize("ends with term")).endsWith("term");
  }

  @Test
  void resultIsImmutable() {
    assertThat(tokenizer.tokenize("one two")).isUnmodifiable();
  }

  @Test
  void aCustomTokenizerCanReplaceTheDefault() {
    Tokenizer everyCharacter =
        text -> text.chars().mapToObj(c -> String.valueOf((char) c)).toList();

    assertThat(everyCharacter.tokenize("ab")).containsExactly("a", "b");
  }

  @Test
  void standardIsEquivalentToRootLocale() {
    var withLocale = Tokenizer.standard(Locale.ROOT);

    assertThat(tokenizer.tokenize("Refund 3.14")).isEqualTo(withLocale.tokenize("Refund 3.14"));
  }

  @Test
  void rejectsNulls() {
    assertThatNullPointerException().isThrownBy(() -> tokenizer.tokenize(null));
    assertThatNullPointerException().isThrownBy(() -> Tokenizer.standard(null));
  }
}
