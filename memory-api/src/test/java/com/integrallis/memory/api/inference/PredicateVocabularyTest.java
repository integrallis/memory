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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The synonymy half of predicate resolution — what morphology provably cannot reach. */
class PredicateVocabularyTest {

  @TempDir Path folder;

  private Path vocabulary(String contents) throws Exception {
    var file = folder.resolve("relations.tsv");
    Files.writeString(file, contents);
    return file;
  }

  @Test
  void aVocabularyResolvesSynonymsThatShareNoLetters() throws Exception {
    // The measured case: "spouse" and "married" name one relation, and no affix rule or stemmer
    // will ever connect them. This is the whole reason the SPI exists.
    var file =
        vocabulary(
            """
            # alias\tcanonical\tcardinality\tinverse
            married\tspouse\tone\tspouse
            born-in\tbirthplace\tone
            speaks\tlanguage\tmany
            """);
    var resolver = PredicateResolver.using(PredicateVocabulary.fromTsv(file));

    assertThat(resolver.resolve("married")).isEqualTo("spouse");
    assertThat(resolver.resolve("spouse")).isEqualTo("spouse");
    assertThat(resolver.resolve("born-in")).isEqualTo("birthplace");
  }

  @Test
  void morphologyRunsFirstSoTheFileNeedNotListEveryInflection() throws Exception {
    // "is-married-to" is nowhere in the file. It reduces to "married" first, and the one row for
    // "married" then covers it — which is what keeps a vocabulary a domain map rather than a
    // spelling list.
    var resolver =
        PredicateResolver.using(
            PredicateVocabulary.fromTsv(vocabulary("married\tspouse\tone\tspouse\n")));

    assertThat(resolver.resolve("is-married-to")).isEqualTo("spouse");
    assertThat(resolver.resolve("MARRIED  TO")).isEqualTo("spouse");
  }

  @Test
  void anUnknownRelationKeepsItsCanonicalFormRatherThanBeingDropped() throws Exception {
    var resolver =
        PredicateResolver.using(PredicateVocabulary.fromTsv(vocabulary("married\tspouse\n")));

    // A vocabulary is a partial map. Discarding what it does not list would silently lose every
    // claim about anything the deployment had not thought to enumerate.
    assertThat(resolver.resolve("is-director-of")).isEqualTo("director");
  }

  @Test
  void cardinalityComesFromTheRelationWhenTheVocabularyDeclaresIt() throws Exception {
    var resolver =
        PredicateResolver.using(
            vocab(
                """
                married\tspouse\tone
                speaks\tlanguage\tmany
                """));

    // A marriage is single-valued because of what marriage is, not because of any sentence about
    // it. Where the vocabulary knows, its declaration beats the extractor's per-sentence guess.
    assertThat(resolver.singleValued("is-married-to")).contains(true);
    assertThat(resolver.singleValued("speaks")).contains(false);
    // And where it does not know, it says nothing rather than guessing on the caller's behalf.
    assertThat(resolver.singleValued("director")).isEmpty();
  }

  @Test
  void aDeclaredInverseNamesTheRelationInsteadOfInventingALabel() throws Exception {
    var resolver =
        PredicateResolver.using(
            vocab(
                """
                married\tspouse\tone\tspouse
                parent\tparent\tmany\tchild
                """));

    assertThat(resolver.inverse("spouse")).contains("spouse"); // symmetric
    assertThat(resolver.inverse("parent")).contains("child"); // not symmetric
    assertThat(resolver.inverse("director")).isEmpty();
  }

  @Test
  void bothStagesSwitchOffIndependently() throws Exception {
    var terms = vocab("married\tspouse\tone\n");

    assertThat(PredicateResolver.using(terms).resolve("is-married-to")).isEqualTo("spouse");
    // Vocabulary alone: no morphology, so the affixed spelling never reaches the lookup.
    assertThat(PredicateResolver.of(false, terms).resolve("is-married-to"))
        .isEqualTo("is-married-to");
    assertThat(PredicateResolver.of(false, terms).resolve("married")).isEqualTo("spouse");
    // Neither: raw, but still lowercased and hyphenated — that is a key, not a technique.
    assertThat(PredicateResolver.passthrough().resolve("Is Married To")).isEqualTo("is-married-to");
    assertThat(PredicateResolver.morphologyOnly().resolve("married")).isEqualTo("married");
  }

  @Test
  void combiningVocabulariesLetsTheFirstDefineTheTerm() {
    var first = PredicateVocabulary.of(Map.of("married", PredicateVocabulary.Term.of("spouse")));
    var second = PredicateVocabulary.of(Map.of("married", PredicateVocabulary.Term.of("wedlock")));

    assertThat(PredicateVocabulary.combined(java.util.List.of(first, second)).lookup("married"))
        .map(PredicateVocabulary.Term::canonical)
        .contains("spouse");
  }

  @Test
  void theDefaultKnowsNothingBecauseTheBenchmarksOwnOntologyIsNotOurs() {
    // FactConsolidation derives from Wikidata, so shipping Wikidata's properties would raise our
    // score and mean nothing. Empty by default is a measurement decision, not an oversight.
    assertThat(PredicateVocabulary.none().lookup("married")).isEmpty();
    assertThat(PredicateResolver.morphologyOnly().resolve("married")).isEqualTo("married");
  }

  @Test
  void aMalformedRowCostsItsOwnTermAndNotTheFile() throws Exception {
    var resolver =
        PredicateResolver.using(
            vocab(
                """
                # a comment

                nonsense-with-no-canonical
                married\tspouse\tone
                """));

    assertThat(resolver.resolve("married")).isEqualTo("spouse");
  }

  @Test
  void aVocabularyThatCannotBeReadFailsLoudly() {
    // Loading silently to empty would look exactly like a vocabulary that decided nothing, and the
    // arm would report "the vocabulary did not help" when the truth is it never loaded.
    assertThatExceptionOfType(UncheckedIOException.class)
        .isThrownBy(() -> PredicateVocabulary.fromTsv(folder.resolve("absent.tsv")));
  }

  @Test
  void termsCarryNoOpinionUnlessGivenOne() {
    var term = PredicateVocabulary.Term.of("spouse");
    assertThat(term.singleValued()).isEqualTo(Optional.empty());
    assertThat(term.inverse()).isEqualTo(Optional.empty());
  }

  private PredicateVocabulary vocab(String contents) throws Exception {
    return PredicateVocabulary.fromTsv(vocabulary(contents));
  }
}
