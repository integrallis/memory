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

import org.junit.jupiter.api.Test;

/**
 * The cases come from a real extraction run, not from imagination: 25 chunks of the
 * FactConsolidation sample through this project's own prompt on 2026-09-05.
 */
class PredicateCanonTest {

  @Test
  void spellingsOfOneRelationBecomeOneKey() {
    // The measured family: 10 uses of "married", 6 of "married-to", plus the copula form. Three
    // keys meant a later marriage could not supersede an earlier one.
    assertThat(PredicateCanon.canonical("married")).isEqualTo("married");
    assertThat(PredicateCanon.canonical("married-to")).isEqualTo("married");
    assertThat(PredicateCanon.canonical("is-married-to")).isEqualTo("married");
  }

  @Test
  void bothEndsComeOffWhenBothArePresent() {
    assertThat(PredicateCanon.canonical("is-director-of")).isEqualTo("director");
    assertThat(PredicateCanon.canonical("has-author")).isEqualTo("author");
    assertThat(PredicateCanon.canonical("author-of")).isEqualTo("author");
    assertThat(PredicateCanon.canonical("is-a-citizen-of")).isEqualTo("citizen");
    assertThat(PredicateCanon.canonical("is-chief-executive-officer-of"))
        .isEqualTo("chief-executive-officer");
  }

  @Test
  void relationsThatMerelyShareAStemAreLeftAlone() {
    // The safety property, and the reason this is morphological rather than stem-based: an agent
    // and a place are different claims, and fusing them would make a company's founder supersede
    // its founding city.
    assertThat(PredicateCanon.canonical("founded-by"))
        .isNotEqualTo(PredicateCanon.canonical("founded-in"));
    assertThat(PredicateCanon.canonical("created-by"))
        .isNotEqualTo(PredicateCanon.canonical("created-in"));
    assertThat(PredicateCanon.canonical("works-in"))
        .isNotEqualTo(PredicateCanon.canonical("works-in-the-field"));
  }

  @Test
  void theAuxiliaryComesOffButTheRoleParticleStays() {
    assertThat(PredicateCanon.canonical("was-founded-by")).isEqualTo("founded-by");
    assertThat(PredicateCanon.canonical("was-educated-at")).isEqualTo("educated-at");
    assertThat(PredicateCanon.canonical("is-located-in")).isEqualTo("located-in");
    assertThat(PredicateCanon.canonical("was-performed-by")).isEqualTo("performed-by");
  }

  @Test
  void caseAndSpacingNeverMakeTwoKeys() {
    assertThat(PredicateCanon.canonical("Is Married To")).isEqualTo("married");
    assertThat(PredicateCanon.canonical("  DIRECTOR of  ")).isEqualTo("director");
  }

  @Test
  void aPredicateThatIsOnlyAnAffixSurvivesRatherThanVanishing() {
    // Stripping to nothing would make every such claim share one empty key and supersede each
    // other, which is worse than leaving an odd predicate alone.
    assertThat(PredicateCanon.canonical("is")).isEqualTo("is");
    assertThat(PredicateCanon.canonical("of")).isEqualTo("of");
    assertThat(PredicateCanon.canonical("has")).isEqualTo("has");
  }

  @Test
  void nothingInNothingOut() {
    assertThat(PredicateCanon.canonical(null)).isEmpty();
    assertThat(PredicateCanon.canonical("   ")).isEmpty();
  }
}
