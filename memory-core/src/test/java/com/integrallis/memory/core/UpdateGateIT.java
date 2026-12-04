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
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** #70: update gate — same entity without explicit update signal is a possible update. */
class UpdateGateIT {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final float[] EMB = new float[] {1.0f, 0.0f, 0.0f};

  private static final float[] SIMILAR = new float[] {0.8f, 0.6f, 0.0f}; // cosine 0.8 to EMB
  private static final float[] ORTHOGONAL = new float[] {0.0f, 1.0f, 0.0f}; // cosine 0 to EMB

  private BruteForceVectorIndex index;
  private MemoryStore store;
  private AdmissionSettings gateOn;

  @BeforeEach
  void setUp() {
    index = new BruteForceVectorIndex(3);
    store = new MemoryStore(new InMemoryDocumentStore(), index);
    gateOn =
        AdmissionSettings.defaults()
            .withUpdateGate(true, 0.75)
            .withExtractionPolicy(
                AdmissionSettings.defaults()
                    .extractionPolicy()
                    .withSalience(com.integrallis.memory.api.extraction.ExtractionSalience.ALL));
  }

  @AfterEach
  void tearDown() {
    store.close();
  }

  @Test
  void defaultSettingsHaveUpdateGateOff() {
    assertThat(AdmissionSettings.defaults().updateGate()).isFalse();
  }

  @Test
  void describeIncludesUpdateGateWhenEnabled() {
    var desc = gateOn.describe();
    assertThat(desc).contains("updateGate@0.75");
  }

  @Test
  void sameEntityWithoutUpdateSignalIsPossibleUpdate() {
    var incumbent =
        MemoryRecord.create(
            "i1",
            SCOPE,
            MemoryType.SEMANTIC,
            "Jordan works at Acme.",
            Map.of("subject", "jordan", "predicate", "employer"),
            T0);
    store.admit(
        incumbent,
        EMB,
        AdmissionSettings.defaults(),
        MemoryGovernor.none(),
        T0,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));

    var candidate =
        MemoryRecord.create(
            "c1",
            SCOPE,
            MemoryType.SEMANTIC,
            "Jordan works at Beta.",
            Map.of("subject", "jordan", "predicate", "employer"),
            T0.plusSeconds(10));
    var decision =
        store.admit(
            candidate,
            SIMILAR,
            gateOn,
            MemoryGovernor.none(),
            T0.plusSeconds(10),
            com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                "test: writes the engine directly"));

    assertThat(decision).isInstanceOf(AdmissionDecision.PossibleUpdate.class);
    var pu = (AdmissionDecision.PossibleUpdate) decision;
    assertThat(pu.incumbentId()).isEqualTo("i1");
    assertThat(pu.reason()).contains("no updateSignal=true");
    // Measured against the incumbent's stored vector, not assumed.
    assertThat(pu.similarity()).isCloseTo(0.8, org.assertj.core.data.Offset.offset(1e-6));
    assertThat(store.get(SCOPE, "i1")).isPresent();
    assertThat(store.get(SCOPE, "c1")).isPresent();
  }

  @Test
  void aSignalledUpdateBelowTheGateSimilarityIsStillAPossibleUpdate() {
    var incumbent =
        MemoryRecord.create(
            "i5",
            SCOPE,
            MemoryType.SEMANTIC,
            "Jordan works at Acme.",
            Map.of("subject", "jordan", "predicate", "employer"),
            T0);
    store.admit(
        incumbent,
        EMB,
        AdmissionSettings.defaults(),
        MemoryGovernor.none(),
        T0,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));

    var candidate =
        MemoryRecord.create(
            "c5",
            SCOPE,
            MemoryType.SEMANTIC,
            "Jordan now works at Beta.",
            Map.of("subject", "jordan", "predicate", "employer", "updateSignal", "true"),
            T0.plusSeconds(10));
    var decision =
        store.admit(
            candidate,
            ORTHOGONAL,
            gateOn,
            MemoryGovernor.none(),
            T0.plusSeconds(10),
            com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                "test: writes the engine directly"));

    assertThat(decision).isInstanceOf(AdmissionDecision.PossibleUpdate.class);
    var pu = (AdmissionDecision.PossibleUpdate) decision;
    assertThat(pu.similarity()).isCloseTo(0.0, org.assertj.core.data.Offset.offset(1e-6));
    assertThat(pu.reason()).contains("below the gate's 0.75");
  }

  @Test
  void anIncumbentWithoutAStoredVectorFailsTheGateAndSaysSo() {
    var incumbent =
        MemoryRecord.create(
            "i6",
            SCOPE,
            MemoryType.SEMANTIC,
            "Jordan works at Acme.",
            Map.of("subject", "jordan", "predicate", "employer"),
            T0);
    store.admit(
        incumbent,
        EMB,
        AdmissionSettings.defaults(),
        MemoryGovernor.none(),
        T0,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));
    assertThat(index.delete(SCOPE, "i6")).isTrue();

    var candidate =
        MemoryRecord.create(
            "c6",
            SCOPE,
            MemoryType.SEMANTIC,
            "Jordan now works at Beta.",
            Map.of("subject", "jordan", "predicate", "employer", "updateSignal", "true"),
            T0.plusSeconds(10));
    var decision =
        store.admit(
            candidate,
            EMB,
            gateOn,
            MemoryGovernor.none(),
            T0.plusSeconds(10),
            com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                "test: writes the engine directly"));

    assertThat(decision).isInstanceOf(AdmissionDecision.PossibleUpdate.class);
    var pu = (AdmissionDecision.PossibleUpdate) decision;
    assertThat(pu.similarity()).isNaN();
    assertThat(pu.reason()).contains("no stored vector");
  }

  @Test
  void sameEntityWithUpdateSignalSupersedes() {
    var incumbent =
        MemoryRecord.create(
            "i2",
            SCOPE,
            MemoryType.SEMANTIC,
            "Jordan works at Acme.",
            Map.of("subject", "jordan", "predicate", "employer"),
            T0);
    store.admit(
        incumbent,
        EMB,
        AdmissionSettings.defaults(),
        MemoryGovernor.none(),
        T0,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));

    var candidate =
        MemoryRecord.create(
            "c2",
            SCOPE,
            MemoryType.SEMANTIC,
            "Jordan now works at Beta.",
            Map.of(
                "subject", "jordan",
                "predicate", "employer",
                "updateSignal", "true"),
            T0.plusSeconds(10));
    var decision =
        store.admit(
            candidate,
            EMB,
            gateOn,
            MemoryGovernor.none(),
            T0.plusSeconds(10),
            com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                "test: writes the engine directly"));

    assertThat(decision).isInstanceOf(AdmissionDecision.Contradicts.class);
  }

  @Test
  void differentEntityAdmitsBesideWhenGateIsOn() {
    var incumbent =
        MemoryRecord.create(
            "i3",
            SCOPE,
            MemoryType.SEMANTIC,
            "Jordan works at Acme.",
            Map.of("subject", "jordan", "predicate", "employer"),
            T0);
    store.admit(
        incumbent,
        EMB,
        AdmissionSettings.defaults(),
        MemoryGovernor.none(),
        T0,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));

    var candidate =
        MemoryRecord.create(
            "c3",
            SCOPE,
            MemoryType.SEMANTIC,
            "Dana works at Beta.",
            Map.of("subject", "dana", "predicate", "employer"),
            T0.plusSeconds(10));
    var decision =
        store.admit(
            candidate,
            new float[] {0.0f, 1.0f, 0.0f},
            gateOn,
            MemoryGovernor.none(),
            T0.plusSeconds(10),
            com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                "test: writes the engine directly"));

    assertThat(decision).isInstanceOf(AdmissionDecision.Admitted.class);
  }

  @Test
  void gateOffAllowsSupersessionWithoutSignal() {
    var incumbent =
        MemoryRecord.create(
            "i4",
            SCOPE,
            MemoryType.SEMANTIC,
            "Jordan works at Acme.",
            Map.of("subject", "jordan", "predicate", "employer"),
            T0);
    store.admit(
        incumbent,
        EMB,
        AdmissionSettings.defaults(),
        MemoryGovernor.none(),
        T0,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));

    var candidate =
        MemoryRecord.create(
            "c4",
            SCOPE,
            MemoryType.SEMANTIC,
            "Jordan works at Beta.",
            Map.of("subject", "jordan", "predicate", "employer"),
            T0.plusSeconds(10));
    var decision =
        store.admit(
            candidate,
            EMB,
            AdmissionSettings.defaults(),
            MemoryGovernor.none(),
            T0.plusSeconds(10),
            com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                "test: writes the engine directly"));

    assertThat(decision).isInstanceOf(AdmissionDecision.Contradicts.class);
  }
}
