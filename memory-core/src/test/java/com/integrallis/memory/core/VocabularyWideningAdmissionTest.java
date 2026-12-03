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
import com.integrallis.memory.api.inference.PredicateEquivalence;
import com.integrallis.memory.api.inference.PredicateVocabulary;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * A declared vocabulary corrects a claim across relation names at admission. The widening lookup
 * found the incumbent under the equivalent name and the incumbent filter then dropped it for not
 * having the candidate's own name, so the correction never fired: found while reviewing #54.
 */
class VocabularyWideningAdmissionTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "geo");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant T1 = Instant.parse("2026-04-01T00:00:00Z");

  private final MemoryStore store =
      new MemoryStore(
          new InMemoryDocumentStore(),
          new BruteForceVectorIndex(3),
          null,
          RetrievalSettings.defaults().semanticOnly());

  @AfterEach
  void tearDown() {
    store.close();
  }

  private AdmissionDecision admit(
      String id, String predicate, String object, Instant at, float[] v) {
    return store.admit(
        MemoryRecord.create(
            id,
            SCOPE,
            MemoryType.SEMANTIC,
            "Uluru is in " + object + ".",
            Map.of("subject", "uluru", "predicate", predicate, "object", object),
            at),
        v,
        AdmissionSettings.defaults().withoutSemanticDedup(),
        d -> {},
        at,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));
  }

  @Test
  void aCorrectionUnderAnEquivalentRelationNameSupersedesTheIncumbent() {
    store.predicateEquivalence(
        PredicateEquivalence.fromVocabulary(
            PredicateVocabulary.of(
                Map.of(
                    "location", PredicateVocabulary.Term.of("location"),
                    "located-in", PredicateVocabulary.Term.of("location")))));
    admit("first", "location", "Asia", T0, new float[] {1, 0, 0});

    var decision = admit("second", "located-in", "Oceania", T1, new float[] {0, 1, 0});

    assertThat(decision).isInstanceOf(AdmissionDecision.Contradicts.class);
    assertThat(((AdmissionDecision.Contradicts) decision).invalidatedId()).isEqualTo("first");
    assertThat(store.get(SCOPE, "first").orElseThrow().validity().isOpenValidity()).isFalse();
  }

  @Test
  void withoutAVocabularyTheTwoNamesStayTwoClaims() {
    admit("first", "location", "Asia", T0, new float[] {1, 0, 0});

    var decision = admit("second", "located-in", "Oceania", T1, new float[] {0, 1, 0});

    assertThat(decision).isInstanceOf(AdmissionDecision.Admitted.class);
    assertThat(store.get(SCOPE, "first").orElseThrow().validity().isOpenValidity()).isTrue();
  }
}
