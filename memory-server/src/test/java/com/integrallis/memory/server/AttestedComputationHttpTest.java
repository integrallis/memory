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

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.Embedder;
import java.util.List;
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
 * #59 over HTTP: an attested value is written with its attestation, and every read (store, get,
 * search, update) says whether a record is attested or asserted; an attestation naming nothing is a
 * 400, an update to new text drops the old attestation, and {@code /config} states the policy.
 */
@SpringBootTest(properties = {"memory.server.facts.enabled=false"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AttestedComputationHttpTest {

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

  static final Map<String, Object> SUM =
      Map.of(
          "runtime", "memory-builtin/1",
          "computation", "sum",
          "executor", "billing-batch",
          "attester", "pipeline:invoices",
          "parameters", List.of(Map.of("name", "net", "type", "decimal", "required", true)),
          "inputs", Map.of("net", "40.00", "tax", "2.50"),
          "output", "42.50");

  private org.springframework.test.web.servlet.ResultActions store(Map<String, Object> body)
      throws Exception {
    return mvc.perform(
        post("/api/v1/memories")
            .contentType(MediaType.APPLICATION_JSON)
            .content(json.writeValueAsString(Authored.body(body))));
  }

  private String idOf(org.springframework.test.web.servlet.ResultActions result) throws Exception {
    return json.readTree(result.andReturn().getResponse().getContentAsString())
        .path("data")
        .path("id")
        .asString();
  }

  @Test
  void anAttestedValueIsWrittenAndEveryReadSaysAttestedOrAsserted() throws Exception {
    var attested =
        store(
                Map.of(
                    "userId", "attest-a",
                    "memoryType", "semantic",
                    "text", "The March invoice total is 42.50.",
                    "authority", "PIPELINE",
                    "attestation", SUM))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.data.provenance").value("attested"))
            .andExpect(jsonPath("$.data.attestation.computation").value("sum"))
            .andExpect(jsonPath("$.data.attestation.inputs.net").value("40.00"))
            .andExpect(jsonPath("$.data.attestation.parameters[0].required").value(true))
            .andExpect(jsonPath("$.data.attestation.output").value("42.50"))
            .andExpect(jsonPath("$.data.metadata['attestation.output']").value("42.50"));
    var id = idOf(attested);
    store(
            Map.of(
                "userId", "attest-a",
                "memoryType", "semantic",
                "text", "The April invoice total will be about 45."))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.data.provenance").value("asserted"))
        .andExpect(jsonPath("$.data.attestation").doesNotExist());

    mvc.perform(get("/api/v1/memories/semantic/" + id).param("userId", "attest-a"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.provenance").value("attested"))
        .andExpect(jsonPath("$.data.attestation.runtime").value("memory-builtin/1"));

    mvc.perform(
            post("/api/v1/memories/search")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Map.of("userId", "attest-a", "query", "invoice total"))))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.length()").value(2))
        .andExpect(
            jsonPath("$.data[?(@.provenance == 'attested')].text")
                .value(hasItem("The March invoice total is 42.50.")))
        .andExpect(
            jsonPath("$.data[?(@.provenance == 'asserted')].text")
                .value(hasItem("The April invoice total will be about 45.")))
        .andExpect(
            jsonPath("$.data[?(@.provenance == 'asserted')].text")
                .value(not(hasItem("The March invoice total is 42.50."))));
  }

  @Test
  void anUpdateToNewTextDropsTheOldAttestationAndTheSameTextKeepsIt() throws Exception {
    var id =
        idOf(
            store(
                    Map.of(
                        "userId", "attest-b",
                        "memoryType", "semantic",
                        "text", "The March invoice total is 42.50.",
                        "attestation", SUM))
                .andExpect(status().isCreated()));

    mvc.perform(
            put("/api/v1/memories/semantic/" + id)
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Authored.body(
                            Map.of(
                                "userId", "attest-b",
                                "memoryType", "semantic",
                                "text", "The March invoice total is 45.00.")))))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.provenance").value("asserted"))
        .andExpect(jsonPath("$.data.metadata['attestation.output']").doesNotExist());
  }

  @Test
  void anAttestationThatNamesNothingIsA400() throws Exception {
    store(
            Map.of(
                "userId", "attest-c",
                "memoryType", "semantic",
                "text", "x",
                "attestation", Map.of("runtime", " ")))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error", containsString("names nothing")));
  }

  @Test
  void configStatesThePolicy() throws Exception {
    mvc.perform(get("/api/v1/config"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.attestedComputation", containsString("attested|asserted")))
        .andExpect(jsonPath("$.data.attestedComputation", containsString("shell=false")))
        .andExpect(
            jsonPath("$.data.attestedComputation", containsString("computations=product,sha256")))
        .andExpect(jsonPath("$.data.validator").value("none"));
  }
}
