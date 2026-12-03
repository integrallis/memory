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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.admission.AdmissionDecision;
import com.integrallis.memory.api.admission.TypedDecisionGate;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.facade.Memory;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

/**
 * The typed decision gate (#69) through the server: with {@code
 * memory.server.admission.decision-gate.enabled=true} the served store asks the installed gate
 * whether a claim on an incumbent's (subject, predicate) duplicates, contradicts or adds to it, at
 * the configured thresholds, and {@code /api/v1/config} names that path. {@link
 * SupersessionToggleTest} holds the (subject, predicate) path's report.
 *
 * <p>The gate here is a deterministic one an application could define as its own bean (the server
 * installs an application's {@code @Primary TypedDecisionGate}, and in the test profile the
 * model-backed bean is not built); the model-backed gate needs weights and is not exercised in this
 * build.
 */
@SpringBootTest(
    properties = {
      "memory.server.admission.decision-gate.enabled=true",
      "memory.server.admission.decision-gate.duplicate-threshold=0.7",
      "memory.server.admission.decision-gate.contradiction-threshold=0.8"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
class SupersessionGateHttpTest {

  /** "also" marks an addition; anything else on the same key is a correction, both at 0.9. */
  static final class AlsoMeansNew implements TypedDecisionGate {
    @Override
    public Result classify(MemoryRecord candidate, MemoryRecord incumbent) {
      return candidate.content().contains(" also ")
          ? new Result(Decision.NEW, 0.9)
          : new Result(Decision.CONTRADICTS, 0.9);
    }
  }

  @TestConfiguration
  static class Toys {
    @Bean
    TypedDecisionGate alsoMeansNew() {
      return new AlsoMeansNew();
    }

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

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "gate-jordan");
  private static final Instant MON = Instant.parse("2026-03-02T00:00:00Z");
  private static final Instant TUE = Instant.parse("2026-03-03T00:00:00Z");
  private static final Instant WED = Instant.parse("2026-03-04T00:00:00Z");

  @Autowired private MockMvc mvc;
  @Autowired private Memory memory;

  private static MemoryRecord claim(String id, String value, Instant at) {
    return MemoryRecord.create(
        id,
        SCOPE,
        MemoryType.SEMANTIC,
        value,
        Map.of("subject", "jordan", "predicate", "city", "authority", "HUMAN"),
        at);
  }

  @Test
  void theGateDecidesWhetherAClaimOnTheKeyIsACorrection() {
    var who = Principal.user("gate-jordan", "acme");
    memory.remember(who, claim("v1", "jordan lives in berlin", MON));

    // The (subject, predicate) rule would retire berlin here; the gate says this one is new, so it
    // is stored beside berlin. NEW keeps near-duplicate handling, and this deterministic toy
    // embedder puts the two texts on one axis, so it is reported as a near duplicate of berlin.
    assertThat(memory.remember(who, claim("v2", "jordan also lives in lisbon", TUE)))
        .isInstanceOfSatisfying(
            AdmissionDecision.NearDuplicate.class,
            near -> assertThat(near.existingId()).isEqualTo("v1"));
    // A confident contradiction still supersedes, through the same trust and valid-time rules.
    assertThat(memory.remember(who, claim("v3", "jordan lives in porto", WED)))
        .isInstanceOf(AdmissionDecision.Contradicts.class);
  }

  @Test
  void theRunningServerNamesThePathAndItsThresholds() throws Exception {
    mvc.perform(get("/api/v1/config"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.supersede").value("true"))
        .andExpect(
            jsonPath("$.data.supersedePath")
                .value(
                    "typed-decision-gate duplicate>=0.7 new>=0.7 contradicts>=0.8 timeout=PT10S"
                        + " fallback=subject-predicate"))
        .andExpect(jsonPath("$.data.decisionGate").value("true"))
        .andExpect(
            jsonPath("$.data.decisionGateRoute").value("custom " + AlsoMeansNew.class.getName()))
        .andExpect(jsonPath("$.data.decisionGateEvidence").value("unmeasured"))
        .andExpect(jsonPath("$.data.decisionGateFallbacks").value("0"));
  }
}
