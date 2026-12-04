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
import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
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
 * #22 over HTTP: the REST surface requires a write authority, refuses a missing or unknown one with
 * 400 before anything runs, and a scope policy that does not admit the writer answers 403 with the
 * reason. /config reports the policy the store enforces.
 */
@SpringBootTest(
    properties = {
      "memory.server.admission.policy.may-admit=ALL",
      "memory.server.admission.policy.may-supersede=HUMAN,PIPELINE",
      "memory.server.admission.policy.scopes=default/locked=HUMAN/HUMAN"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
class WriteAuthorityHttpTest {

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

  private org.springframework.test.web.servlet.ResultActions write(Map<String, Object> body)
      throws Exception {
    return mvc.perform(
        post("/api/v1/memories")
            .contentType(MediaType.APPLICATION_JSON)
            .content(json.writeValueAsString(body)));
  }

  @Test
  void aWriteWithoutAnAuthorityIsA400NotADefault() throws Exception {
    write(Map.of("userId", "jordan", "memoryType", "semantic", "text", "Jordan prefers email."))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error", containsString("write authority")));
  }

  @Test
  void anUnknownAuthorityIsA400() throws Exception {
    write(Map.of("userId", "jordan", "memoryType", "semantic", "text", "x", "authority", "ROOT"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error", containsString("ROOT")));
  }

  @Test
  void aWriteWithAnAuthorityIsStoredAndCarriesIt() throws Exception {
    write(
            Map.of(
                "userId",
                "jordan",
                "memoryType",
                "semantic",
                "text",
                "Jordan prefers tea.",
                "authority",
                "hook"))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.success", is(true)));
  }

  @Test
  void aScopeWhosePolicyDoesNotAdmitTheWriterAnswers403WithTheReason() throws Exception {
    write(
            Map.of(
                "userId",
                "locked",
                "memoryType",
                "semantic",
                "text",
                "Locked note.",
                "authority",
                "AGENT"))
        .andExpect(status().isForbidden())
        .andExpect(jsonPath("$.error", containsString("AGENT may not admit")));
    write(
            Map.of(
                "userId",
                "locked",
                "memoryType",
                "semantic",
                "text",
                "Locked note.",
                "authority",
                "HUMAN"))
        .andExpect(status().isCreated());
  }

  /**
   * The report gives the default policy and how many segments override it, never which: a segment's
   * name is another tenant's user id (#499 review, the owner's /config decision for attachments: a
   * count only).
   */
  @Test
  void configReportsTheDefaultPolicyAndACountOfOverrides() throws Exception {
    mvc.perform(get("/api/v1/config"))
        .andExpect(status().isOk())
        .andExpect(
            jsonPath("$.data.admissionPolicy", is("default: admit=ALL supersede=HUMAN,PIPELINE")))
        .andExpect(jsonPath("$.data.admissionPolicyOverrides", is("1")))
        .andExpect(content().string(org.hamcrest.Matchers.not(containsString("default/locked"))));
  }
}
