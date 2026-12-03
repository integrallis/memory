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

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.admission.TypedDecisionGate;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.ObjectMapper;

/**
 * A decision gate that fails never fails an admission (#456 review): the (subject, predicate) rule
 * decides, the write answers as it would with the gate off, and {@code /api/v1/config} counts the
 * failure and names the timeout.
 */
@SpringBootTest(
    properties = {
      "memory.server.admission.decision-gate.enabled=true",
      "memory.server.admission.decision-gate.timeout=PT0.5S"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
class SupersessionGateFailureHttpTest {

  @TestConfiguration
  static class Toys {
    @Bean
    TypedDecisionGate failing() {
      return (MemoryRecord candidate, MemoryRecord incumbent) -> {
        throw new IllegalStateException("model unavailable");
      };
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

  @Autowired private MockMvc mvc;
  private final ObjectMapper json = new ObjectMapper();

  private org.springframework.test.web.servlet.ResultActions claim(String object) throws Exception {
    return mvc.perform(
        post("/api/v1/memories")
            .contentType(MediaType.APPLICATION_JSON)
            .content(
                json.writeValueAsString(
                    Map.of(
                        "userId", "gate-fail",
                        "memoryType", "semantic",
                        "authority", "HUMAN",
                        "subject", "gate-fail",
                        "predicate", "city",
                        "object", object,
                        "text", "Gate-fail lives in " + object + "."))));
  }

  @Test
  void aFailingGateLeavesTheSubjectPredicateRuleToDecideAndIsCounted() throws Exception {
    claim("Berlin").andExpect(status().isCreated());
    claim("Lisbon")
        .andExpect(status().isCreated())
        .andExpect(header().string("Memory-Decision", "CONTRADICTS"));

    mvc.perform(get("/api/v1/config"))
        .andExpect(jsonPath("$.data.decisionGate").value("true"))
        .andExpect(jsonPath("$.data.decisionGateFailures").value("1"))
        .andExpect(jsonPath("$.data.decisionGateTimeout").value("PT0.5S"));
  }
}
