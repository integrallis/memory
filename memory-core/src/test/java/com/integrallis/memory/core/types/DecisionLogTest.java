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
package com.integrallis.memory.core.types;

import static com.integrallis.memory.core.types.AgentTypesFixture.SCOPE;
import static com.integrallis.memory.core.types.AgentTypesFixture.admit;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.temporal.InvalidationClaim;
import com.integrallis.memory.api.temporal.InvalidationReason;
import com.integrallis.memory.core.MemoryStore;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * #40: a decision is what was decided, why, and the evidence it was derived from. The log keeps the
 * order decisions were made in, and a decision's evidence says which of it is still believed.
 */
class DecisionLogTest {

  private static final Instant T0 = Instant.parse("2026-05-01T09:00:00Z");
  private static final Instant T1 = Instant.parse("2026-05-02T09:00:00Z");
  private static final Instant T2 = Instant.parse("2026-05-03T09:00:00Z");
  private static final Instant NOW = Instant.parse("2026-05-04T09:00:00Z");

  private MemoryStore store;

  @BeforeEach
  void setUp() {
    store = AgentTypesFixture.store();
    admit(store, "e-1", "semantic", "p95 latency is 40 ms on the new index.", Map.of(), T0);
    admit(store, "e-2", "semantic", "The old index costs 3x the memory.", Map.of(), T0);
  }

  @AfterEach
  void tearDown() {
    store.close();
  }

  private void decide(String id, String decision, Instant at, String... pairs) {
    var metadata = new java.util.HashMap<String, String>();
    for (var i = 0; i < pairs.length; i += 2) {
      metadata.put(pairs[i], pairs[i + 1]);
    }
    admit(store, id, AgentTypes.DECISION, decision, metadata, at);
  }

  @Test
  void theLogIsChronologicalAndEachEntryCarriesItsRationaleAndEvidence() {
    decide(
        "d-2",
        "Ship the new index.",
        T2,
        "rationale",
        "Faster and smaller.",
        "derivedFrom",
        "e-1,e-2");
    decide(
        "d-1",
        "Benchmark the new index.",
        T1,
        "rationale",
        "We had no numbers.",
        "derivedFrom",
        "e-2");

    var log = DecisionLog.of(store.records(SCOPE), NOW);

    assertThat(log.decisions()).extracting(DecisionLog.Decision::key).containsExactly("d-1", "d-2");
    var ship = log.decision("d-2").orElseThrow();
    assertThat(ship.decision()).isEqualTo("Ship the new index.");
    assertThat(ship.rationale()).isEqualTo("Faster and smaller.");
    assertThat(ship.evidenceIds()).containsExactly("e-1", "e-2");
    assertThat(log.evidenceOf(ship).believed())
        .extracting(MemoryRecord::id)
        .containsExactly("e-1", "e-2");
    assertThat(log.problems()).isEmpty();
  }

  @Test
  void evidenceRetractedSinceIsNamedSoTheDecisionCanBeRevisited() {
    decide("d-1", "Ship the new index.", T1, "rationale", "Fast.", "derivedFrom", "e-1,e-2");
    store.invalidate(
        SCOPE, "e-1", InvalidationClaim.of(T2, InvalidationReason.RETRACTED, "riley", T2));

    var log = DecisionLog.of(store.records(SCOPE), NOW);
    var evidence = log.evidenceOf(log.decision("d-1").orElseThrow());

    assertThat(evidence.believed()).extracting(MemoryRecord::id).containsExactly("e-2");
    assertThat(evidence.noLongerBelieved()).extracting(MemoryRecord::id).containsExactly("e-1");
    assertThat(evidence.missing()).isEmpty();
    // As of when the decision was made, all of it held.
    var then = DecisionLog.of(store.records(SCOPE), T1);
    assertThat(then.evidenceOf(then.decision("d-1").orElseThrow()).believed()).hasSize(2);
  }

  @Test
  void evidenceThatIsGoneIsMissingNotSilentlyDropped() {
    decide("d-1", "Ship it.", T1, "rationale", "Fast.", "derivedFrom", "e-1,gone");

    var log = DecisionLog.of(store.records(SCOPE), NOW);

    assertThat(log.evidenceOf(log.decision("d-1").orElseThrow()).missing()).containsExactly("gone");
  }

  @Test
  void aDecisionWithoutRationaleOrEvidenceIsLoggedAndReported() {
    decide("d-1", "Ship it.", T1);

    var log = DecisionLog.of(store.records(SCOPE), NOW);

    assertThat(log.decisions()).hasSize(1);
    assertThat(log.problems())
        .extracting(AgentTypes.Problem::reason)
        .anySatisfy(r -> assertThat(r).contains("rationale"))
        .anySatisfy(r -> assertThat(r).contains("derivedFrom"));
  }

  @Test
  void evidenceInAnotherSegmentIsRefusedAtAdmission() {
    // The store's own derivation rule (#40 relies on it rather than restating it): erasing the
    // evidence's segment must not leave a decision elsewhere restating it.
    var other = MemoryScope.of("acme", "someone-else");
    store.admit(
        MemoryRecord.create("foreign", other, "semantic", "Elsewhere.", Map.of(), T0),
        AgentTypesFixture.vector("foreign"),
        com.integrallis.memory.api.admission.AdmissionSettings.defaults(),
        d -> {},
        T0,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));

    assertThatThrownBy(
            () -> decide("d-1", "Ship it.", T1, "rationale", "Because.", "derivedFrom", "foreign"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("another segment");
  }
}
