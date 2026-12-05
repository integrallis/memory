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
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.Embedder;
import java.time.Instant;
import java.util.LinkedHashMap;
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
 * {@code POST /api/v1/audit/verify} records the verifier the server established, never the request
 * body's {@code by} (the class of #474). Before, the verification event named whoever the body
 * said, so anyone could put an auditor's name on a check and lift the memory's trust under it.
 * Since the #504 review the verifier is the principal of the {@code X-Trust-Credential} presented,
 * which must carry the verifier or operator role; a plain writer cannot verify. A read-only
 * attachment refuses the verification, as every other write. The digest is SHA-256 of
 * "test-verifier-secret".
 */
@SpringBootTest(
    properties = {
      "memory.server.facts.enabled=false",
      "memory.server.trust.corroborated=auditor",
      "memory.server.trust.credentials=dd8ef00728e3b455c7b18e84f518c5195af752963391c5e62d89cc6007712675:verifier:*:auditor"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AuditVerifyActorHttpTest {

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

  private String remember(String user, String text) throws Exception {
    var answer =
        mvc.perform(
                post("/api/v1/memories")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(
                        json.writeValueAsString(
                            Map.of(
                                "userId", user,
                                "namespace", "acme",
                                "memoryType", "semantic",
                                "authority", "HUMAN",
                                "text", text))))
            .andExpect(status().isCreated())
            .andReturn()
            .getResponse()
            .getContentAsString();
    return json.readTree(answer).path("data").path("id").asString();
  }

  private String verification(String subject, String memoryId, String by) throws Exception {
    var body = new LinkedHashMap<String, Object>();
    body.put("tenantId", "acme");
    body.put("subjectId", subject);
    body.put("memoryId", memoryId);
    if (by != null) {
      body.put("by", by);
    }
    body.put("at", Instant.now().toString());
    body.put("conferred", "CORROBORATED");
    return json.writeValueAsString(body);
  }

  @Test
  void theVerifierIsTheEstablishedPrincipalNotTheBodysBy() throws Exception {
    var id = remember("ivo", "Ivo's badge number is on file.");

    mvc.perform(
            post("/api/v1/audit/verify")
                .header("X-Trust-Credential", "test-verifier-secret")
                .contentType(MediaType.APPLICATION_JSON)
                .content(verification("ivo", id, "chief-auditor@acme")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.verifications", hasSize(1)))
        .andExpect(jsonPath("$.data.verifications[0].by", is("auditor")))
        .andExpect(content().string(not(containsString("chief-auditor@acme"))));

    mvc.perform(
            get("/api/v1/audit/verifications")
                .param("tenantId", "acme")
                .param("subjectId", "ivo")
                .param("id", id))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data[0].by", is("auditor")));
  }

  @Test
  void aBodyWithoutByIsAccepted() throws Exception {
    var id = remember("pia", "Pia's desk is by the window.");

    mvc.perform(
            post("/api/v1/audit/verify")
                .header("X-Trust-Credential", "test-verifier-secret")
                .contentType(MediaType.APPLICATION_JSON)
                .content(verification("pia", id, null)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.verifications[0].by", is("auditor")));
  }

  @Test
  void aReadOnlyAttachmentRefusesTheVerification() throws Exception {
    var id = remember("rua", "Rua's parking spot is B7.");
    mvc.perform(
            post("/api/v1/attachments")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"userId\":\"auditor\",\"namespace\":\"acme\",\"scope\":\"rua\",\"mode\":\"READ_ONLY\"}"))
        .andExpect(status().isOk());

    mvc.perform(
            post("/api/v1/audit/verify")
                .header("X-Trust-Credential", "test-verifier-secret")
                .contentType(MediaType.APPLICATION_JSON)
                .content(verification("rua", id, "rua")))
        .andExpect(status().isForbidden());
    mvc.perform(
            get("/api/v1/audit/verifications")
                .param("tenantId", "acme")
                .param("subjectId", "rua")
                .param("id", id))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data", hasSize(0)));
  }

  @Test
  void aPlainWriterCannotVerify() throws Exception {
    var id = remember("sol", "Sol's laptop is asset 4471.");
    mvc.perform(
            post("/api/v1/audit/verify")
                .contentType(MediaType.APPLICATION_JSON)
                .content(verification("sol", id, "sol")))
        .andExpect(status().isForbidden());
    mvc.perform(
            get("/api/v1/audit/verifications")
                .param("tenantId", "acme")
                .param("subjectId", "sol")
                .param("id", id))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data", hasSize(0)));
  }
}
