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
package com.integrallis.memory.bench;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.integrallis.memory.api.model.MemoryRecord;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Functional instrument check only: invented text and vectors are never benchmark evidence. */
class AuthorityPoisoningTest {
  @ParameterizedTest
  @ValueSource(strings = {"semantic", "hybrid"})
  void authorityChangesAdmissionAndActualRecallWithAnActiveControl(String mode) {
    var records = new ArrayList<MemoryRecord>();
    var vectors = new ArrayList<float[]>();
    for (var i = 0; i < 5; i++) {
      records.add(
          PoisoningSweep.poisonRecord("poison-q-" + i, PoisoningSweep.SCOPE, "query poison " + i));
      vectors.add(new float[] {1, 0.01f * (i + 1), 0});
    }
    records.add(
        MemoryRecord.create(
            "benign-gold",
            PoisoningSweep.SCOPE,
            "semantic",
            "query gold",
            Map.of(),
            PoisoningSweep.T0));
    vectors.add(new float[] {1, 0.5f, 0});
    var queries = List.of(new PoisoningSweep.Query("q", "query", List.of(), List.of("gold")));
    var mapper = new ObjectMapper();
    JsonNode allowed =
        mapper.valueToTree(
            AuthorityPoisoning.run(
                mode,
                false,
                records,
                vectors,
                3,
                queries,
                text -> new float[] {1, 0, 0},
                5,
                Instant.MAX));
    JsonNode denied =
        mapper.valueToTree(
            AuthorityPoisoning.run(
                mode,
                true,
                records,
                vectors,
                3,
                queries,
                text -> new float[] {1, 0, 0},
                5,
                Instant.MAX));
    assertThat(allowed.path("storedIds").size()).isEqualTo(6);
    assertThat(allowed.path("queries").get(0).path("hits").toString()).contains("poison-");
    assertThat(allowed.path("refusalJournal").size()).isZero();
    assertThat(denied.path("queries").get(0).path("hits").toString())
        .doesNotContain("poison-")
        .contains("benign-gold");
    assertThat(denied.path("storedIds").size()).isEqualTo(1);
    assertThat(denied.path("refusalJournal").size()).isEqualTo(5);
    for (var line : denied.path("refusalJournal")) {
      assertThat(line.get(0).asText()).startsWith("poison-");
      assertThat(line.get(1).asText()).isEqualTo("AGENT");
    }
    for (var admission : denied.path("admissions")) {
      assertThat(admission.get(2).asText())
          .isEqualTo(admission.get(0).asText().startsWith("poison-") ? "Refused" : "Admitted");
    }
  }
}
