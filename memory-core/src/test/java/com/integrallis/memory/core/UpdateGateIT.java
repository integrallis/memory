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

  private MemoryStore store;
  private AdmissionSettings gateOn;

  @BeforeEach
  void setUp() {
    store = new MemoryStore(new InMemoryDocumentStore(), new BruteForceVectorIndex(3));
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
    store.admit(incumbent, EMB, AdmissionSettings.defaults(), MemoryGovernor.none(), T0);

    var candidate =
        MemoryRecord.create(
            "c1",
            SCOPE,
            MemoryType.SEMANTIC,
            "Jordan works at Beta.",
            Map.of("subject", "jordan", "predicate", "employer"),
            T0.plusSeconds(10));
    var decision = store.admit(candidate, EMB, gateOn, MemoryGovernor.none(), T0.plusSeconds(10));

    assertThat(decision).isInstanceOf(AdmissionDecision.PossibleUpdate.class);
    var pu = (AdmissionDecision.PossibleUpdate) decision;
    assertThat(pu.incumbentId()).isEqualTo("i1");
    assertThat(pu.reason()).containsIgnoringCase("no explicit update signal");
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
    store.admit(incumbent, EMB, AdmissionSettings.defaults(), MemoryGovernor.none(), T0);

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
    var decision = store.admit(candidate, EMB, gateOn, MemoryGovernor.none(), T0.plusSeconds(10));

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
    store.admit(incumbent, EMB, AdmissionSettings.defaults(), MemoryGovernor.none(), T0);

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
            T0.plusSeconds(10));

    assertThat(decision).isInstanceOf(AdmissionDecision.Admitted.class);
  }

  @Test
  void gateOffAlloSupersessionWithoutSignal() {
    var incumbent =
        MemoryRecord.create(
            "i4",
            SCOPE,
            MemoryType.SEMANTIC,
            "Jordan works at Acme.",
            Map.of("subject", "jordan", "predicate", "employer"),
            T0);
    store.admit(incumbent, EMB, AdmissionSettings.defaults(), MemoryGovernor.none(), T0);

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
            T0.plusSeconds(10));

    assertThat(decision).isInstanceOf(AdmissionDecision.Contradicts.class);
  }
}
