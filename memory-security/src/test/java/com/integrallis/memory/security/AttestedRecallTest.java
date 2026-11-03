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
package com.integrallis.memory.security;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.admission.AdmissionJournal;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.provenance.Attestation;
import com.integrallis.memory.api.provenance.ProvenanceKind;
import com.integrallis.memory.api.provenance.Trust;
import com.integrallis.memory.api.provenance.Validation;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.core.validation.AttestedComputationValidator;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * #59 in retrieval: a recalled attested value is distinguishable from an asserted one, and with the
 * attested-computation validator installed the honest one is confirmed, the tampered one withheld,
 * and the asserted one handed out visibly unresolvable.
 */
class AttestedRecallTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "billing");
  private static final Principal SELF = Principal.user("billing", "acme");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant T1 = Instant.parse("2026-04-01T00:00:00Z");

  private MemoryStore engine;
  private SecuredMemoryStore store;
  private final List<AdmissionJournal.Entry> lines = new ArrayList<>();

  @BeforeEach
  void setUp() {
    engine =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(3),
            null,
            RetrievalSettings.defaults().semanticOnly());
    engine.admissionJournal(AdmissionJournal.inMemory(lines));
    store = SecuredMemoryStore.withDefaults(engine);

    var inputs = new LinkedHashMap<String, String>();
    inputs.put("net", "40.00");
    inputs.put("tax", "2.50");
    var honest = AttestedComputationValidator.attest("sum", inputs, "billing-batch", "");
    var tampered =
        new Attestation(
            honest.runtime(),
            honest.computation(),
            honest.executor(),
            "",
            List.of(),
            honest.inputs(),
            "44.50");
    remember("attested", "The March invoice total is 42.50.", honest);
    remember("tampered", "The February invoice total is 44.50.", tampered);
    remember("asserted", "The April invoice total is about 45.", null);
  }

  private void remember(String id, String content, Attestation attestation) {
    var metadata = new HashMap<String, String>(Map.of("authority", "PIPELINE"));
    if (attestation != null) {
      attestation.putInto(metadata);
    }
    engine.remember(
        MemoryRecord.create(id, SCOPE, MemoryType.SEMANTIC, content, metadata, T0),
        new float[] {1, 0, 0});
  }

  @AfterEach
  void tearDown() {
    engine.close();
  }

  private Map<String, MemoryRecord> recall() {
    return store.recall(SELF, SCOPE, new float[] {1, 0, 0}, 10, MemoryFilter.any(), T1).stream()
        .collect(Collectors.toMap(MemoryRecord::id, Function.identity()));
  }

  @Test
  void aRecalledAttestedValueIsDistinguishableFromAnAssertedOne() {
    var found = recall();

    assertThat(found).containsOnlyKeys("attested", "tampered", "asserted");
    assertThat(ProvenanceKind.of(found.get("attested").metadata()))
        .isEqualTo(ProvenanceKind.ATTESTED);
    assertThat(Attestation.of(found.get("attested").metadata()).orElseThrow().computation())
        .isEqualTo("sum");
    assertThat(ProvenanceKind.of(found.get("asserted").metadata()))
        .isEqualTo(ProvenanceKind.ASSERTED);
    // Without a validator a declared attestation is only a declaration: nothing says it was
    // checked.
    assertThat(found.get("attested").metadata()).doesNotContainKey(Validation.STATUS_KEY);
  }

  @Test
  void withTheValidatorTheHonestValueIsConfirmedTheTamperedOneWithheld() {
    store.validator(new AttestedComputationValidator());
    lines.clear();

    var found = recall();

    assertThat(found).containsOnlyKeys("attested", "asserted");
    assertThat(found.get("attested").metadata()).containsEntry(Validation.STATUS_KEY, "CONFIRMED");
    assertThat(found.get("asserted").metadata())
        .containsEntry(Validation.STATUS_KEY, "UNRESOLVABLE");
    assertThat(lines)
        .anySatisfy(
            line -> {
              assertThat(line.recordId()).isEqualTo("tampered");
              assertThat(line.outcome()).isEqualTo(AdmissionJournal.Outcome.VERIFIED);
              assertThat(line.detail()).contains("REFUTED").contains("attested-computation");
            });
    // A confirmed re-run is a verification, and it confers what any confirmation does.
    assertThat(Trust.of(engine.get(SCOPE, "attested").orElseThrow().metadata()))
        .isEqualTo(Trust.CORROBORATED);
  }
}
