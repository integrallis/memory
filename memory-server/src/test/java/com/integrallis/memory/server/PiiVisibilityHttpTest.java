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
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.ObjectMapper;

/**
 * #462 through the server: an operational fact with a version string and a private host address is
 * not PII, so an agent reading the channel finds it; a real phone number still raises the record to
 * CONFIDENTIAL, and the write response and the record's metadata say so instead of the record
 * silently disappearing from agents' reads.
 */
@SpringBootTest(properties = {"memory.server.facts.enabled=false"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class PiiVisibilityHttpTest {

  @TestConfiguration
  static class Toys {
    @Bean
    Embedder embedder() {
      return new Embedder() {
        @Override
        public float[] embed(String text) {
          return new float[] {1, 0, 0, 0};
        }

        @Override
        public int dimension() {
          return 4;
        }
      };
    }
  }

  @Autowired private MockMvc mvc;
  private final ObjectMapper json = new ObjectMapper();

  private ResultActions send(String path, Map<String, ?> body) throws Exception {
    return mvc.perform(
        post(path).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)));
  }

  private ResultActions store(String user, String text) throws Exception {
    return send(
        "/api/v1/memories",
        Map.of("userId", user, "memoryType", "semantic", "text", text, "authority", "HUMAN"));
  }

  @Test
  void anAgentReadsAnOperationalFactWithAVersionAndAPrivateHost() throws Exception {
    store("pii-ops", "Atlas release 2026.11.3 is live on host 10.0.4.12.")
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.data.metadata.pii").doesNotExist())
        .andExpect(jsonPath("$.data.metadata.piiSensitivity").doesNotExist());

    send(
            "/api/v1/memories/search",
            Map.of("userId", "pii-ops", "agentId", "atlas-assistant", "query", "Atlas release"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data[0].text", containsString("2026.11.3")));
  }

  @Test
  void aPhoneNumberRaisesSensitivityAndTheWriteSaysSo() throws Exception {
    store("pii-phone", "Dana's mobile is 415-555-0192.")
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.data.metadata.pii").value("PHONE"))
        .andExpect(
            jsonPath("$.data.metadata.piiSensitivity").value("INTERNAL->CONFIDENTIAL (PHONE)"))
        .andExpect(jsonPath("$.message", containsString("raised its sensitivity")))
        .andExpect(jsonPath("$.message", containsString("agent principals")));
  }
}
