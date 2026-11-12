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
package com.integrallis.memory.core;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.inference.PredicateEquivalence;
import com.integrallis.memory.api.inference.PredicateVocabulary;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The equivalence seam, pinned at the two behaviours that matter.
 *
 * <p>The default must change nothing — every measurement in `EVIDENCE.md` was taken under it — and
 * a declared vocabulary must widen a lookup without ever merging relations it was not told to
 * merge. The second is pinned with {@code founded-by} against {@code founded-in} because that is
 * the pair whose embedding similarity (0.889) killed the inferred version of this feature.
 */
class PredicateEquivalenceTest {

  private static PredicateVocabulary vocabularyOf(Map<String, String> aliasToCanonical) {
    return predicate ->
        Optional.ofNullable(aliasToCanonical.get(predicate))
            .map(c -> new PredicateVocabulary.Term(c, Optional.empty(), Optional.empty()));
  }

  @Test
  @DisplayName("the default widens nothing, so admission behaves exactly as it always has")
  void noneWidensNothing() {
    assertThat(PredicateEquivalence.none().alternativesFor("location", List.of("located-in")))
        .isEmpty();
  }

  @Test
  @DisplayName("a declared vocabulary widens to relations it maps onto the same canonical term")
  void vocabularyWidensToItsOwnSynonyms() {
    var equivalence =
        PredicateEquivalence.fromVocabulary(
            vocabularyOf(Map.of("location", "location", "located-in", "location")));

    assertThat(equivalence.alternativesFor("location", List.of("located-in", "capital")))
        .containsExactly("located-in");
  }

  @Test
  @DisplayName("relations the vocabulary does not equate are never merged, however alike they read")
  void differentRelationsStayDifferent() {
    // founded-by and founded-in embed at 0.889 -- above fourteen of the twenty pairs that MUST
    // merge -- which is why the inferred equivalence was rejected. A declared vocabulary that maps
    // them to different canonical terms must keep them apart no matter how similar they look.
    var equivalence =
        PredicateEquivalence.fromVocabulary(
            vocabularyOf(Map.of("founded-by", "founder", "founded-in", "founding-place")));

    assertThat(equivalence.alternativesFor("founded-by", List.of("founded-in"))).isEmpty();
  }

  @Test
  @DisplayName("an unknown relation widens to nothing rather than guessing")
  void unknownRelationWidensToNothing() {
    var equivalence = PredicateEquivalence.fromVocabulary(vocabularyOf(Map.of("spouse", "spouse")));

    assertThat(equivalence.alternativesFor("nickname", List.of("spouse", "alias"))).isEmpty();
  }

  @Test
  @DisplayName("domain agreement: predicates whose objects overlap above the threshold merge")
  void domainAgreementMergesWhenObjectsOverlap() {
    var domains =
        Map.of(
            "location",
            Set.of("Berlin", "Paris", "Tokyo"),
            "located-in",
            Set.of("Berlin", "Paris", "London"));
    var equivalence =
        PredicateEquivalence.fromDomainAgreement(domains::get, 0.5); // Jaccard = 2/4 = 0.5

    assertThat(equivalence.alternativesFor("location", List.of("located-in")))
        .containsExactly("located-in");
  }

  @Test
  @DisplayName("domain agreement: predicates below the threshold stay separate")
  void domainAgreementKeepsLowOverlapSeparate() {
    var domains =
        Map.of(
            "location",
            Set.of("Berlin", "Paris", "Tokyo", "Sydney", "Cairo"),
            "located-in",
            Set.of("Berlin", "Paris"));
    var equivalence =
        PredicateEquivalence.fromDomainAgreement(domains::get, 0.75); // Jaccard = 2/5 = 0.4

    assertThat(equivalence.alternativesFor("location", List.of("located-in"))).isEmpty();
  }

  @Test
  @DisplayName("domain agreement: founded-by and founded-in stay separate (people vs places)")
  void domainAgreementRejectsTheKillerPair() {
    var domains =
        Map.of(
            "founded-by",
            Set.of("Ada Lovelace", "Grace Hopper", "Alan Turing"),
            "founded-in",
            Set.of("London", "Cambridge", "Princeton"));
    var equivalence = PredicateEquivalence.fromDomainAgreement(domains::get, 0.1);

    assertThat(equivalence.alternativesFor("founded-by", List.of("founded-in"))).isEmpty();
  }

  @Test
  @DisplayName("domain agreement: an unknown predicate widens to nothing rather than guessing")
  void unknownPredicateWidensToNothing() {
    var domains = Map.of("spouse", Set.of("Alice", "Bob"));
    var equivalence = PredicateEquivalence.fromDomainAgreement(domains::get, 0.5);

    assertThat(equivalence.alternativesFor("nickname", List.of("spouse", "alias"))).isEmpty();
  }

  @Test
  @DisplayName("i18n: aliases in any language equate when they share a canonical term")
  void aliasesInAnyLanguageEquate() {
    // Nothing in the equivalence is English. A deployment mapping its own vocabulary onto canonical
    // terms gets cross-language correction for free, which is the whole reason this is declared
    // rather than inferred from how alike two words look.
    var equivalence =
        PredicateEquivalence.fromVocabulary(
            vocabularyOf(
                Map.of(
                    "manager", "manager",
                    "responsable-de", "manager",
                    "vorgesetzter", "manager",
                    "上司", "manager")));

    assertThat(equivalence.alternativesFor("上司", List.of("responsable-de", "vorgesetzter")))
        .containsExactlyInAnyOrder("responsable-de", "vorgesetzter");
  }
}
