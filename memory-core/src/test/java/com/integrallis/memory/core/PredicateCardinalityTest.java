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

import com.integrallis.memory.api.admission.AdmissionDecision;
import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.MemoryGovernor;
import com.integrallis.memory.api.inference.PredicateResolver;
import com.integrallis.memory.api.inference.PredicateVocabulary;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Cardinality belongs to the relation, not to one sentence about it.
 *
 * <p>E14 recorded us learning this when "speaks German" retired "speaks French". The fix at the
 * time put {@code cardinality} in each record's metadata, written by the extraction model per claim
 * — so one predicate could disagree with itself between records, and supersession would fire on
 * Monday's claim and not Tuesday's for no reason a user could see.
 *
 * <p>The per-claim guess is now gone entirely: it was measured to cost 2.6 points, in the direction
 * the design predicts — a guess of "many" on a relation that really holds one value suppresses the
 * retirement, the stale value stays current, and a later question is answered from it.
 *
 * <p>These tests pin what replaced it: a declared vocabulary is the only authority, and an
 * undeclared relation is single-valued no matter what the extractor wrote on the record.
 */
class PredicateCardinalityTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant T1 = Instant.parse("2026-03-02T00:00:00Z");

  private static PredicateVocabulary declaring(String predicate, boolean singleValued) {
    return term ->
        term.equals(predicate)
            ? Optional.of(
                new PredicateVocabulary.Term(
                    predicate, Optional.of(singleValued), Optional.empty()))
            : Optional.empty();
  }

  /**
   * Admit two claims on one (subject, predicate) with different values, and report what the store
   * decided about the second.
   *
   * <p>Asserting on the {@link AdmissionDecision} rather than on what recall returns: supersession
   * is a write-path decision, and testing it through retrieval would let a ranking change disguise
   * itself as a cardinality change.
   */
  private AdmissionDecision secondClaimDecision(
      PredicateVocabulary vocabulary, String extractorSaid) {
    try (var store =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(3),
            new Bm25TextIndex(),
            RetrievalSettings.defaults())) {
      store.predicateSchema(PredicateResolver.using(vocabulary));

      var metadata =
          Map.of("subject", "jordan", "predicate", "language", "cardinality", extractorSaid);
      store.admit(
          MemoryRecord.create("first", SCOPE, MemoryType.SEMANTIC, "french", metadata, T0),
          new float[] {1, 0, 0},
          AdmissionSettings.defaults(),
          MemoryGovernor.none(),
          T0,
          com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
              "test: writes the engine directly"));
      return store.admit(
          MemoryRecord.create("second", SCOPE, MemoryType.SEMANTIC, "german", metadata, T1),
          new float[] {0, 1, 0},
          AdmissionSettings.defaults(),
          MemoryGovernor.none(),
          T1,
          com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
              "test: writes the engine directly"));
    }
  }

  @Test
  @DisplayName("a declared multi-valued relation keeps both claims, overruling the extractor")
  void declaredMultiValuedOverrulesTheExtractor() {
    // The extractor says "one" on every claim -- the E14 failure -- and the deployment's schema
    // says a person may speak several languages. The schema must win, or a declaration is
    // decoration.
    assertThat(secondClaimDecision(declaring("language", false), "one"))
        .isInstanceOf(AdmissionDecision.Admitted.class);
  }

  @Test
  @DisplayName("a declared single-valued relation supersedes, overruling the extractor")
  void declaredSingleValuedOverrulesTheExtractor() {
    assertThat(secondClaimDecision(declaring("language", true), "many"))
        .isInstanceOf(AdmissionDecision.Contradicts.class);
  }

  @Test
  @DisplayName("with no vocabulary the relation is single-valued and the guess is ignored")
  void withoutAVocabularyTheRelationIsSingleValued() {
    // Both of these used to follow the extractor, so "many" kept both claims. It no longer does.
    // This is the removal, stated as the contract it now is rather than left implicit.
    assertThat(secondClaimDecision(PredicateVocabulary.none(), "many"))
        .isInstanceOf(AdmissionDecision.Contradicts.class);
    assertThat(secondClaimDecision(PredicateVocabulary.none(), "one"))
        .isInstanceOf(AdmissionDecision.Contradicts.class);
  }

  @Test
  @DisplayName("a vocabulary silent about this relation does not fall through to the extractor")
  void silenceDoesNotFallThrough() {
    assertThat(secondClaimDecision(declaring("employer", true), "many"))
        .isInstanceOf(AdmissionDecision.Contradicts.class);
  }

  @Test
  @DisplayName("the extractor's guess cannot change any outcome")
  void theGuessIsInert() {
    // The property the removal is really about: for every vocabulary state, what the extractor
    // wrote makes no difference. A test per case would pass while leaving that unstated.
    for (var vocabulary :
        java.util.List.of(
            PredicateVocabulary.none(),
            declaring("language", true),
            declaring("language", false))) {
      assertThat(secondClaimDecision(vocabulary, "many"))
          .isInstanceOf(secondClaimDecision(vocabulary, "one").getClass());
    }
  }
}
