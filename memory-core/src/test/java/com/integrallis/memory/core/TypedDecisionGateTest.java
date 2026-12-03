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
import com.integrallis.memory.api.admission.TypedDecisionGate;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.LinkedHashMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * #69: Typed decision gate at admission. When a decision model is installed, it classifies the
 * relationship between a candidate and the incumbent as DUPLICATE, CONTRADICTS, or NEW, replacing
 * the (subject, predicate) key match.
 */
class TypedDecisionGateTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");

  private MemoryStore store;

  @AfterEach
  void tearDown() {
    if (store != null) {
      store.close();
    }
  }

  private MemoryStore storeWithGate(TypedDecisionGate gate) {
    var s =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(16),
            new Bm25TextIndex(),
            RetrievalSettings.defaults());
    s.typedDecisionGate(gate);
    return s;
  }

  private AdmissionDecision admit(String id, String content, Instant at) {
    var metadata = new LinkedHashMap<String, String>();
    metadata.put("subject", "project-alpha");
    metadata.put("predicate", "owner");
    var vector = new float[16];
    vector[0] = 1.0f;
    return store.admit(
        MemoryRecord.create(id, SCOPE, MemoryType.SEMANTIC, content, metadata, at),
        vector,
        AdmissionSettings.defaults(),
        MemoryGovernor.none(),
        at,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));
  }

  @Test
  void whenNoGateIsSet_usesLegacySubjectPredicateLogic() {
    // No gate installed → the store falls back to (s,p) matching.
    store = storeWithGate(null);

    var first = admit("m1", "Alice owns project alpha.", T0);
    assertThat(first).isInstanceOf(AdmissionDecision.Admitted.class);

    var second = admit("m2", "Bob owns project alpha.", T0);
    assertThat(second).isInstanceOf(AdmissionDecision.Contradicts.class);
  }

  @Test
  void duplicateDecisionAboveThreshold_skipsLegacyLogic() {
    // Gate says DUPLICATE with high confidence → exact duplicate, no (s,p) lookup.
    store =
        storeWithGate(
            (candidate, incumbent) ->
                new TypedDecisionGate.Result(TypedDecisionGate.Decision.DUPLICATE, 0.95));

    var first = admit("m1", "Alice owns project alpha.", T0);
    assertThat(first).isInstanceOf(AdmissionDecision.Admitted.class);

    var second = admit("m2", "Bob owns project alpha.", T0);
    assertThat(second).isInstanceOf(AdmissionDecision.ExactDuplicate.class);
  }

  @Test
  void newDecisionAboveThreshold_storesBesideWithoutSupersession() {
    // Gate says NEW with high confidence → stores beside, no (s,p) lookup.
    store =
        storeWithGate(
            (candidate, incumbent) ->
                new TypedDecisionGate.Result(TypedDecisionGate.Decision.NEW, 0.95));

    var first = admit("m1", "Alice owns project alpha.", T0);
    assertThat(first).isInstanceOf(AdmissionDecision.Admitted.class);

    var second = admit("m2", "Bob owns project alpha.", T0);
    // NEW means no supersession; near-duplicate handling still runs (#475 review R4), and this
    // fixture's vectors are identical, so it is stored and reported as a near duplicate.
    assertThat(second).isInstanceOf(AdmissionDecision.NearDuplicate.class);

    // Both coexist.
    var recalled =
        store.recall(
            SCOPE,
            "owner",
            queryVector(),
            10,
            com.integrallis.memory.api.query.MemoryFilter.any(),
            T0);
    assertThat(recalled).hasSize(2);
  }

  @Test
  void contradictsDecisionAboveThreshold_fallsThroughToLegacyLogic() {
    // CONTRADICTS is special: the gate is uncertain, so the store still runs the (s,p)
    // supersession logic as a fallback. The legacy path finds the incumbent and supersedes it.
    store =
        storeWithGate(
            (candidate, incumbent) ->
                new TypedDecisionGate.Result(TypedDecisionGate.Decision.CONTRADICTS, 0.95));

    var first = admit("m1", "Alice owns project alpha.", T0);
    assertThat(first).isInstanceOf(AdmissionDecision.Admitted.class);

    var second = admit("m2", "Bob owns project alpha.", T0);
    assertThat(second).isInstanceOf(AdmissionDecision.Contradicts.class);
  }

  @Test
  void lowConfidence_fallsThroughToLegacyLogic() {
    // Confidence below threshold → ignore gate and run legacy (s,p).
    store =
        storeWithGate(
            (candidate, incumbent) ->
                new TypedDecisionGate.Result(TypedDecisionGate.Decision.NEW, 0.5));

    var first = admit("m1", "Alice owns project alpha.", T0);
    assertThat(first).isInstanceOf(AdmissionDecision.Admitted.class);

    var second = admit("m2", "Bob owns project alpha.", T0);
    // Legacy logic runs because confidence 0.5 < 0.7 threshold.
    assertThat(second).isInstanceOf(AdmissionDecision.Contradicts.class);
  }

  @Test
  void theDuplicateThresholdIsTheOneInstalled() {
    // NEW at 0.75 acts under the default 0.7 and not under 0.8, where the (s,p) rule decides.
    store = storeWithGate(null);
    store.typedDecisionGate(
        (candidate, incumbent) ->
            new TypedDecisionGate.Result(TypedDecisionGate.Decision.NEW, 0.75),
        0.8,
        0.8);

    admit("m1", "Alice owns project alpha.", T0);
    assertThat(admit("m2", "Bob owns project alpha.", T0))
        .isInstanceOf(AdmissionDecision.Contradicts.class);
  }

  @Test
  void aConfidentContradictionSupersedesOnAManyValuedRelation() {
    // The relation is declared many-valued, so the (s,p) rule admits a second owner beside the
    // first. A CONTRADICTS at or above the contradiction threshold is the gate deciding instead.
    store = storeWithGate(null);
    store.typedDecisionGate(
        (candidate, incumbent) ->
            new TypedDecisionGate.Result(TypedDecisionGate.Decision.CONTRADICTS, 0.85),
        MemoryStore.DEFAULT_GATE_DUPLICATE_AT,
        MemoryStore.DEFAULT_GATE_CONTRADICTS_AT);
    store.predicateSchema(manyValuedOwner());

    admit("m1", "Alice owns project alpha.", T0);
    assertThat(admit("m2", "Bob owns project alpha.", T0))
        .isInstanceOf(AdmissionDecision.Contradicts.class);
  }

  @Test
  void aContradictionBelowItsThresholdLeavesCardinalityInCharge() {
    store = storeWithGate(null);
    store.typedDecisionGate(
        (candidate, incumbent) ->
            new TypedDecisionGate.Result(TypedDecisionGate.Decision.CONTRADICTS, 0.75),
        MemoryStore.DEFAULT_GATE_DUPLICATE_AT,
        MemoryStore.DEFAULT_GATE_CONTRADICTS_AT);
    store.predicateSchema(manyValuedOwner());

    admit("m1", "Alice owns project alpha.", T0);
    // Stored beside the first owner (reported as a near duplicate: the fixture's vectors are
    // equal).
    assertThat(admit("m2", "Bob owns project alpha.", T0))
        .isNotInstanceOf(AdmissionDecision.Contradicts.class);
  }

  @Test
  void theSupersessionPathNamesTheRuleAndItsThresholds() {
    store = storeWithGate(null);
    assertThat(store.describeSupersessionPath()).isEqualTo("subject-predicate");
    store.typedDecisionGate(
        (candidate, incumbent) -> new TypedDecisionGate.Result(TypedDecisionGate.Decision.NEW, 1.0),
        0.7,
        0.8);
    assertThat(store.describeSupersessionPath())
        .isEqualTo(
            "typed-decision-gate duplicate>=0.7 new>=0.7 contradicts>=0.8 timeout=PT10S"
                + " fallback=subject-predicate");
  }

  private static com.integrallis.memory.api.inference.PredicateResolver manyValuedOwner() {
    return com.integrallis.memory.api.inference.PredicateResolver.using(
        com.integrallis.memory.api.inference.PredicateVocabulary.of(
            java.util.Map.of(
                "owner",
                new com.integrallis.memory.api.inference.PredicateVocabulary.Term(
                    "owner", java.util.Optional.of(false), java.util.Optional.empty()))));
  }

  private float[] queryVector() {
    var v = new float[16];
    v[0] = 1.0f;
    return v;
  }
}
