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
package com.integrallis.memory.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;

import com.integrallis.memory.api.admission.AdmissionDecision;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.facade.Memory;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

/**
 * The arm that separates atomising from adjudicating, and proof that the switch does something.
 *
 * <p>This is the decisive cell of the attribution question. Graph memory already extracts claims,
 * so if extraction alone carries the effect then the contribution belongs to that line rather than
 * to this one. Answering it requires running a system that atomises and does <em>not</em>
 * supersede.
 *
 * <p>Until 2026-09-10 that arm could not be run at all. {@code AdmissionSettings} carried {@code
 * withoutContradictionDetection()} and nothing outside a unit test could reach it, so the server
 * always adjudicated. A toggle nobody can set is an experiment nobody can run, and this one was
 * sitting under the central claim of a paper.
 *
 * <p>Asserted on the {@link AdmissionDecision}, not through recall: supersession is a write-path
 * decision, and testing it through retrieval would let a ranking change disguise itself as an
 * admission change.
 */
@SpringBootTest(
    properties = {"memory.server.admission.supersede=false", "memory.server.facts.enabled=false"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class SupersessionToggleTest {

  @TestConfiguration
  static class Toys {
    @Bean
    Embedder embedder() {
      return new Embedder() {
        @Override
        public float[] embed(String text) {
          var vector = new float[8];
          vector[Math.floorMod(text.hashCode(), 8)] = 1;
          return vector;
        }

        @Override
        public int dimension() {
          return 8;
        }
      };
    }
  }

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant MON = Instant.parse("2026-03-02T00:00:00Z");
  private static final Instant TUE = Instant.parse("2026-03-03T00:00:00Z");

  @Autowired private MockMvc mvc;
  @Autowired private Memory memory;

  private static MemoryRecord claim(String id, String value, Instant at) {
    return MemoryRecord.create(
        id,
        SCOPE,
        MemoryType.SEMANTIC,
        value,
        Map.of(
            "subject", "jordan", "predicate", "city", "cardinality", "one", "authority", "HUMAN"),
        at);
  }

  @Test
  @DisplayName("with supersession off, a competing claim is admitted rather than superseding")
  void supersessionOffAccumulates() {
    var who = Principal.user("jordan", "acme");
    memory.remember(who, claim("v1", "jordan lives in berlin", MON));
    var second = memory.remember(who, claim("v2", "jordan lives in lisbon", TUE));

    // The whole point of the arm: the store atomised the claim and did NOT adjudicate it.
    // With supersession on this is Contradicts; the difference is the experiment.
    assertThat(second)
        .as("supersede=false must accumulate, or the arm is the same as the default one")
        .isInstanceOf(AdmissionDecision.Admitted.class);
  }

  @Test
  @DisplayName("and the running server says so, from the settings object it will actually use")
  void theArmIsReported() throws Exception {
    mvc.perform(get("/api/v1/config"))
        .andExpect(jsonPath("$.data.admission", containsString("contradictionDetection=false")));
  }

  @Test
  @DisplayName("the path is the (subject, predicate) rule, with no decision gate installed (#69)")
  void thePathIsReported() throws Exception {
    // SupersessionGateHttpTest is the other path: the typed decision gate and its thresholds.
    mvc.perform(get("/api/v1/config"))
        .andExpect(jsonPath("$.data.supersedePath").value("subject-predicate"))
        .andExpect(jsonPath("$.data.decisionGate").value("false"))
        .andExpect(jsonPath("$.data.decisionGateRoute").value(containsString("(off)")))
        // And no admission quota unless one is set (#56; AdmissionQuotaHttpTest sets one).
        .andExpect(jsonPath("$.data.admissionQuota").value("none"));
  }
}
