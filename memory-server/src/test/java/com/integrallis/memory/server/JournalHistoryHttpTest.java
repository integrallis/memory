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
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.admission.AdmissionJournal;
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

/** #50 and #51 over HTTP: a record's journal history and its verifications. */
// The verifier credential (#504 review): SHA-256 of "test-verifier-secret", an AUTHORITATIVE
// verifier.
@SpringBootTest(
    properties = {
      "memory.server.audit.journal=build/journal-history-test.ndjson",
      "memory.server.trust.authoritative=hr-directory",
      "memory.server.trust.credentials=dd8ef00728e3b455c7b18e84f518c5195af752963391c5e62d89cc6007712675:verifier:*:hr-directory"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
class JournalHistoryHttpTest {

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

  @Test
  void aRecordsJournalHistoryAndVerificationsAreReadable() throws Exception {
    var created =
        json.readTree(
            mvc.perform(
                    post("/api/v1/memories")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(
                            json.writeValueAsString(
                                Map.of(
                                    "userId",
                                    "jh-jordan",
                                    "memoryType",
                                    "semantic",
                                    "text",
                                    "Jordan prefers email.",
                                    "authority",
                                    "AGENT"))))
                .andExpect(status().isCreated())
                .andReturn()
                .getResponse()
                .getContentAsString());
    var id = created.path("data").path("id").asString();
    mvc.perform(
            put("/api/v1/memories/semantic/" + id)
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Map.of(
                            "userId",
                            "jh-jordan",
                            "memoryType",
                            "semantic",
                            "text",
                            "Jordan prefers phone.",
                            "authority",
                            "HUMAN"))))
        .andExpect(status().isOk());

    var lines =
        json.readTree(
                mvc.perform(
                        get("/api/v1/audit/journal")
                            .param("tenantId", "default")
                            .param("subjectId", "jh-jordan")
                            .param("id", id))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data", hasSize(3)))
                    .andReturn()
                    .getResponse()
                    .getContentAsString())
            .path("data");
    var outcomes = new java.util.ArrayList<String>();
    lines.forEach(
        line -> outcomes.add(AdmissionJournal.Entry.parse(line.asString()).outcome().name()));
    assertThat(outcomes).containsExactly("ADMITTED", "RETIRED", "ADMITTED");

    mvc.perform(
            get("/api/v1/audit/verifications")
                .param("tenantId", "default")
                .param("subjectId", "jh-jordan")
                .param("id", id))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data", hasSize(0)));
  }

  @Test
  void verificationsAreListedWithTheirVerifier() throws Exception {
    var created =
        json.readTree(
            mvc.perform(
                    post("/api/v1/memories")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(
                            json.writeValueAsString(
                                Map.of(
                                    "userId",
                                    "jh-kim",
                                    "memoryType",
                                    "semantic",
                                    "text",
                                    "Kim's manager is Riley.",
                                    "authority",
                                    "AGENT"))))
                .andExpect(status().isCreated())
                .andReturn()
                .getResponse()
                .getContentAsString());
    var id = created.path("data").path("id").asString();
    mvc.perform(
            post("/api/v1/audit/verify")
                .header("X-Trust-Credential", "test-verifier-secret")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Map.of(
                            "tenantId",
                            "default",
                            "subjectId",
                            "jh-kim",
                            "memoryId",
                            id,
                            "by",
                            "hr-directory",
                            "at",
                            java.time.Instant.now().plusSeconds(5).toString(),
                            "conferred",
                            "AUTHORITATIVE"))))
        .andExpect(status().isOk());

    mvc.perform(
            get("/api/v1/audit/verifications")
                .param("tenantId", "default")
                .param("subjectId", "jh-kim")
                .param("id", id))
        .andExpect(jsonPath("$.data", hasSize(1)))
        // The credential's principal, never the body's "by" (#489, #504 review).
        .andExpect(jsonPath("$.data[0].by", is("hr-directory")))
        .andExpect(jsonPath("$.data[0].conferred", is("AUTHORITATIVE")));
  }
}
