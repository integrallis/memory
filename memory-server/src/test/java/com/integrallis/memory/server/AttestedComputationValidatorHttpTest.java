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

import static org.hamcrest.Matchers.contains;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.Embedder;
import java.util.HashMap;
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
 * #59: with {@code validation.validator=attested-computation}, search re-runs each attested value:
 * the honest one is handed out confirmed, the tampered one is withheld, the asserted one is handed
 * out unresolvable, and {@code /config} names the validator.
 */
@SpringBootTest(
    properties = {
      "memory.server.facts.enabled=false",
      "memory.server.validation.validator=attested-computation"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AttestedComputationValidatorHttpTest {

  @TestConfiguration
  static class Toys {
    @Bean
    Embedder embedder() {
      return new Embedder() {
        @Override
        public float[] embed(String text) {
          return new float[] {1, 0, 0, 0, 0, 0, 0, 0};
        }

        @Override
        public int dimension() {
          return 8;
        }
      };
    }
  }

  @Autowired private MockMvc mvc;
  @Autowired private ObjectMapper json;

  private void store(String text, Map<String, Object> attestation) throws Exception {
    var body = new HashMap<String, Object>();
    body.put("userId", "attest-v");
    body.put("memoryType", "semantic");
    body.put("text", text);
    body.put("authority", "PIPELINE");
    if (attestation != null) {
      body.put("attestation", attestation);
    }
    mvc.perform(
            post("/api/v1/memories")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(body)))
        .andExpect(status().isCreated());
  }

  @Test
  void searchConfirmsTheHonestValueWithholdsTheTamperedOneAndMarksTheAsserted() throws Exception {
    store("The March invoice total is 42.50.", AttestedComputationHttpTest.SUM);
    var tampered = new HashMap<>(AttestedComputationHttpTest.SUM);
    tampered.put("output", "44.50");
    store("The February invoice total is 44.50.", tampered);
    store("The April invoice total will be about 45.", null);

    mvc.perform(
            post("/api/v1/memories/search")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Map.of("userId", "attest-v", "query", "invoice total"))))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.length()").value(2))
        .andExpect(
            jsonPath("$.data[?(@.provenance == 'attested')].metadata.validation")
                .value(contains("CONFIRMED")))
        .andExpect(
            jsonPath("$.data[?(@.provenance == 'asserted')].metadata.validation")
                .value(contains("UNRESOLVABLE")));

    mvc.perform(get("/api/v1/config"))
        .andExpect(jsonPath("$.data.validator").value("attested-computation"));
  }
}
