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
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.Embedder;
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
 * #292's switch, observable: with {@code memory.server.tasks.outcome-gate=true}, {@code /config}
 * says so, an agent-reported success is discarded as unverified (and counted), and a verifier's is
 * promoted.
 */
@SpringBootTest(
    properties = {"memory.server.facts.enabled=false", "memory.server.tasks.outcome-gate=true"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class TaskOutcomeGateHttpTest {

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

  @Autowired private MockMvc mvc;
  private final ObjectMapper json = new ObjectMapper();

  private String begin() throws Exception {
    var response =
        mvc.perform(
                post("/api/v1/tasks")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsString(Map.of("userId", "gate"))))
            .andExpect(status().isCreated())
            .andReturn()
            .getResponse()
            .getContentAsString();
    return json.readTree(response).get("data").get("taskId").asString();
  }

  private void note(String task, String text) throws Exception {
    mvc.perform(
            post("/api/v1/tasks/" + task + "/notes")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("userId", "gate", "text", text))))
        .andExpect(status().isCreated());
  }

  @Test
  void theGateIsOnConfigAndRefusesAnAgentsSuccessButNotAVerifiers() throws Exception {
    mvc.perform(get("/api/v1/config"))
        .andExpect(jsonPath("$.data.taskOutcomeGate").value("true"))
        .andExpect(jsonPath("$.data.sessionStagedUnverified").value("0"));

    var agent = begin();
    note(agent, "Self-certified.");
    mvc.perform(
            post("/api/v1/tasks/" + agent + "/end")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Map.of("userId", "gate", "outcome", "succeeded", "authority", "AGENT"))))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.settlement").value("DISCARDED"))
        .andExpect(jsonPath("$.data.outcomeGate").value(true))
        .andExpect(jsonPath("$.data.gateRefused").value(true));
    mvc.perform(get("/api/v1/config"))
        .andExpect(jsonPath("$.data.sessionStagedUnverified").value("1"));

    var verified = begin();
    note(verified, "Verified.");
    mvc.perform(
            post("/api/v1/tasks/" + verified + "/end")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Map.of(
                            "userId", "gate", "outcome", "succeeded", "authority", "VERIFIER"))))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.settlement").value("PROMOTED"))
        .andExpect(jsonPath("$.data.gateRefused").value(false));
  }
}
