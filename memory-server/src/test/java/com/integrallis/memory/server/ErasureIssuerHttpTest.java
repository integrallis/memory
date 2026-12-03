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
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.erasure.ErasureAuthority;
import com.integrallis.memory.api.inference.Embedder;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

/**
 * #474: the erasure certificate names who the {@link ErasureAuthority} authenticated, never a name
 * the request body typed and never the data subject. Before the fix the erasure ran as {@code
 * Principal.user(subjectId)}, so the certificate's issuer was the subject whose data went, and the
 * response's {@code approvedBy} under the shared secret was the body's {@code issuedBy}, echoed.
 *
 * <p>The installed authority here binds a credential to an identity, as a real one does: {@code
 * dpo-token} is the DPO and nothing else is anyone. The body's {@code issuedBy} is what the caller
 * says about themselves, and the certificate must not take it.
 */
@SpringBootTest(
    properties = {"memory.server.erasure.enabled=true", "memory.server.facts.enabled=false"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ErasureIssuerHttpTest {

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

    /** An authority that knows its callers: one credential, one identity. */
    @Bean
    @Primary
    ErasureAuthority credentialBoundAuthority() {
      return request -> {
        if (request.credential().filter("blank-approver"::equals).isPresent()) {
          // An authority that approves as nobody: Allowed refuses a blank name, so this throws.
          return new ErasureAuthority.Decision.Allowed("");
        }
        return request.credential().filter("dpo-token"::equals).isPresent()
            ? new ErasureAuthority.Decision.Allowed("dpo@acme")
            : new ErasureAuthority.Decision.Denied("unknown credential");
      };
    }
  }

  @Autowired private MockMvc mvc;

  private static String body(String subject, String issuedBy) {
    return """
        {"tenantId":"acme","subjectId":"%s","requestId":"DSAR-474-%s","issuedBy":"%s",\
        "confirmSegment":"acme/%s","dryRun":false}"""
        .formatted(subject, subject, issuedBy, subject);
  }

  @Test
  void theCertificateNamesTheAuthenticatedApproverNotTheBodyOrTheSubject() throws Exception {
    mvc.perform(
            post("/api/v1/memories")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"userId\":\"kade\",\"namespace\":\"acme\",\"memoryType\":\"semantic\",\"authority\":\"HUMAN\","
                        + "\"text\":\"Kade parks on level three.\"}"))
        .andExpect(status().isCreated());

    mvc.perform(
            post("/api/v1/admin/erasure")
                .header("X-Erasure-Credential", "dpo-token")
                .contentType(MediaType.APPLICATION_JSON)
                .content(body("kade", "the-ceo@acme")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.issuedBy", is("dpo@acme")))
        .andExpect(jsonPath("$.data.approvedBy", is("dpo@acme")))
        .andExpect(content().string(not(containsString("the-ceo@acme"))));

    // The record of it says the same, read back later.
    mvc.perform(
            get("/api/v1/admin/erasure/DSAR-474-kade")
                .param("tenantId", "acme")
                .param("subjectId", "kade")
                .header("X-Erasure-Credential", "dpo-token"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.issuedBy", is("dpo@acme")));
  }

  @Test
  void theSubjectIsNeverTheIssuer() throws Exception {
    // A body naming the subject as its issuer changes nothing: the subject did not erase itself.
    mvc.perform(
            post("/api/v1/admin/erasure")
                .header("X-Erasure-Credential", "dpo-token")
                .contentType(MediaType.APPLICATION_JSON)
                .content(body("lane", "lane")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.issuedBy", is("dpo@acme")));
  }

  @Test
  void anApprovalNamingNobodyIsARefusalAndErasesNothing() throws Exception {
    mvc.perform(
            post("/api/v1/memories")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"userId\":\"noa\",\"namespace\":\"acme\",\"memoryType\":\"semantic\","
                        + "\"authority\":\"HUMAN\",\"text\":\"Noa parks on level two.\"}"))
        .andExpect(status().isCreated());

    mvc.perform(
            post("/api/v1/admin/erasure")
                .header("X-Erasure-Credential", "blank-approver")
                .contentType(MediaType.APPLICATION_JSON)
                .content(body("noa", "dpo@acme")))
        .andExpect(status().isForbidden());

    mvc.perform(get("/api/v1/records").param("userId", "noa").param("namespace", "acme"))
        .andExpect(status().isOk())
        .andExpect(content().string(containsString("level two")));
  }

  @Test
  void aCallerTheAuthorityDoesNotKnowIsRefusedWhateverTheBodyClaims() throws Exception {
    mvc.perform(
            post("/api/v1/admin/erasure")
                .header("X-Erasure-Credential", "guess")
                .contentType(MediaType.APPLICATION_JSON)
                .content(body("mona", "dpo@acme")))
        .andExpect(status().isForbidden());
  }
}
