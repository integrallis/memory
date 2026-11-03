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
package com.integrallis.memory.api.provenance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** #59: the attestation is a typed reading of record metadata, and it is part of what was said. */
class AttestationTest {

  private static final Instant T0 = Instant.parse("2026-03-01T09:00:00Z");

  private static Attestation invoiceTotal() {
    var inputs = new LinkedHashMap<String, String>();
    inputs.put("net", "40.00");
    inputs.put("tax", "2.50");
    return new Attestation(
        "memory-builtin/1",
        "sum",
        "billing-batch",
        "pipeline:invoices",
        List.of(
            new Attestation.Parameter("net", "decimal", true),
            new Attestation.Parameter("tax", "decimal", false)),
        inputs,
        "42.50");
  }

  @Test
  void anAttestationRoundTripsThroughMetadataExactly() {
    var metadata = new HashMap<String, String>();
    metadata.put("authority", "PIPELINE");
    invoiceTotal().putInto(metadata);

    assertThat(Attestation.of(metadata)).contains(invoiceTotal());
    assertThat(metadata)
        .containsEntry(Attestation.RUNTIME_KEY, "memory-builtin/1")
        .containsEntry(Attestation.COMPUTATION_KEY, "sum")
        .containsEntry(Attestation.OUTPUT_KEY, "42.50");
    assertThat(ProvenanceKind.of(metadata)).isEqualTo(ProvenanceKind.ATTESTED);
  }

  @Test
  void aRecordWithoutOneIsAsserted() {
    assertThat(Attestation.of(Map.of("authority", "AGENT"))).isEmpty();
    assertThat(Attestation.of(null)).isEmpty();
    assertThat(ProvenanceKind.of(Map.of("authority", "AGENT"))).isEqualTo(ProvenanceKind.ASSERTED);
    assertThat(ProvenanceKind.ASSERTED.declared()).isEqualTo("asserted");
    assertThat(ProvenanceKind.ATTESTED.declared()).isEqualTo("attested");
  }

  @Test
  void separatorsInNamesAndValuesCannotForgeAnExtraInputOrParameter() {
    var tricky =
        new Attestation(
            "memory-builtin/1",
            "sha256",
            "",
            "",
            List.of(new Attestation.Parameter("da|ta;x", "str\\ing", true)),
            Map.of("da|ta;x", "a;b|c\\d"),
            "ff");
    var metadata = new HashMap<String, String>();
    tricky.putInto(metadata);

    var back = Attestation.of(metadata).orElseThrow();

    assertThat(back.inputs()).containsExactly(Map.entry("da|ta;x", "a;b|c\\d"));
    assertThat(back.parameters()).containsExactly(tricky.parameters().getFirst());
  }

  @Test
  void anOkfAttestationWithOnlySomeFieldsIsStillAnAttestation() {
    // OKF declares every field omitempty (pkg/okf/types.go AttestedComputation).
    var partial = new Attestation("python3.12", "", "ci", "", List.of(), Map.of(), "");
    var metadata = new HashMap<String, String>();
    partial.putInto(metadata);

    assertThat(metadata).containsOnlyKeys(Attestation.RUNTIME_KEY, Attestation.EXECUTOR_KEY);
    assertThat(Attestation.of(metadata)).contains(partial);
  }

  @Test
  void anEmptyAttestationIsRefused() {
    assertThatThrownBy(() -> new Attestation("", " ", null, "", List.of(), Map.of(), ""))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("names nothing");
  }

  @Test
  void strippingRemovesEveryAttestationKeyAndNothingElse() {
    var metadata = new HashMap<String, String>();
    metadata.put("authority", "PIPELINE");
    metadata.put("status", "stable");
    invoiceTotal().putInto(metadata);

    Attestation.strip(metadata);

    assertThat(metadata).containsOnlyKeys("authority", "status");
  }

  @Test
  void theCollectionsAreCopiedAndUnmodifiable() {
    var inputs = new LinkedHashMap<String, String>();
    inputs.put("a", "1");
    var params = new java.util.ArrayList<Attestation.Parameter>();
    params.add(new Attestation.Parameter("a", "", false));
    var attestation = new Attestation("r", "c", "", "", params, inputs, "1");
    inputs.put("b", "2");
    params.clear();

    assertThat(attestation.inputs()).containsOnlyKeys("a");
    assertThat(attestation.parameters()).hasSize(1);
    assertThatThrownBy(() -> attestation.inputs().put("c", "3"))
        .isInstanceOf(UnsupportedOperationException.class);
  }

  /**
   * The attestation is said in the same breath as the value, so it is part of content identity: an
   * attested and an asserted reading of the same text are two memories, and a tampered attestation
   * is a different version, never a silent duplicate of the honest one.
   */
  @Test
  void theAttestationIsPartOfTheContentHash() {
    var scope = MemoryScope.of("acme", "billing");
    var asserted = new HashMap<String, String>(Map.of("authority", "AGENT"));
    var attested = new HashMap<>(asserted);
    invoiceTotal().putInto(attested);
    var tampered = new HashMap<>(attested);
    tampered.put(Attestation.OUTPUT_KEY, "43.50");

    var text = "The March invoice total is 42.50.";
    var a = MemoryRecord.create("a", scope, MemoryType.SEMANTIC, text, asserted, T0);
    var b = MemoryRecord.create("b", scope, MemoryType.SEMANTIC, text, attested, T0);
    var c = MemoryRecord.create("c", scope, MemoryType.SEMANTIC, text, tampered, T0);

    assertThat(a.contentHash()).isNotEqualTo(b.contentHash());
    assertThat(b.contentHash()).isNotEqualTo(c.contentHash());
  }
}
