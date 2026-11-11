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

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** #367: the OKF v0.2 text's Attested Computation contract, carried apart from an attestation. */
class ComputationContractTest {

  private static final ComputationContract REVENUE =
      new ComputationContract(
          "bigquery",
          "",
          List.of(new Attestation.Parameter("year", "integer", true)),
          "skills/run-on-bq.md",
          List.of("job_id", "executed_sql", "result"),
          "attesters/sql_equality.py");

  @Test
  void itRoundTripsThroughMetadataUnderItsOwnKeys() {
    var metadata = new HashMap<String, String>();
    REVENUE.putInto(metadata);

    assertThat(metadata)
        .containsEntry(ComputationContract.RUNTIME_KEY, "bigquery")
        .containsEntry(ComputationContract.EXECUTOR_RESOURCE_KEY, "skills/run-on-bq.md")
        .containsEntry(ComputationContract.ATTESTER_RESOURCE_KEY, "attesters/sql_equality.py")
        .doesNotContainKey(ComputationContract.COMPUTATION_KEY);
    assertThat(metadata.keySet()).allMatch(k -> k.startsWith("contract."));
    assertThat(ComputationContract.of(metadata)).contains(REVENUE);
  }

  @Test
  void carryingAContractDoesNotMakeAMemoryAttested() {
    var metadata = new HashMap<String, String>(REVENUE.metadata());

    assertThat(Attestation.of(metadata)).isEmpty();
    assertThat(ProvenanceKind.of(metadata)).isEqualTo(ProvenanceKind.ASSERTED);
  }

  @Test
  void separatorsInAReceiptFieldOrParameterCannotForgeAnExtraEntry() {
    var tricky =
        new ComputationContract(
            "python",
            "lib/x.py",
            List.of(new Attestation.Parameter("a;b|c", "t|u", false)),
            "",
            List.of("job;id", "sql|text"),
            "");

    assertThat(ComputationContract.of(tricky.metadata())).contains(tricky);
  }

  @Test
  void aContractNeedsARuntimeAndNamedReceiptFields() {
    assertThatThrownBy(() -> new ComputationContract("", "", List.of(), "", List.of(), ""))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("runtime");
    assertThatThrownBy(
            () -> new ComputationContract("bigquery", "", List.of(), "", List.of(" "), ""))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(ComputationContract.of(Map.of(ComputationContract.ATTESTER_RESOURCE_KEY, "x.py")))
        .isEmpty();
    assertThat(ComputationContract.of(Map.of("other", "x"))).isEmpty();
  }

  @Test
  void stripRemovesEveryContractKeyAndNothingElse() {
    var metadata = new HashMap<String, String>(REVENUE.metadata());
    metadata.put("authority", "IMPORT");

    ComputationContract.strip(metadata);

    assertThat(metadata).containsOnlyKeys("authority");
  }
}
