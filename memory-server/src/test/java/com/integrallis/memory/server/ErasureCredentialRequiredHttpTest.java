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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.erasure.ErasureAuthority;
import com.integrallis.memory.api.inference.Embedder;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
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
 * #474, owner decision B: until credential identity (S1, #458) brings per-caller capabilities,
 * holding {@code X-Erasure-Credential} is the erasure capability. A caller without it is refused
 * before the {@link ErasureAuthority} is asked, so an installed authority that would allow a
 * request on its other fields alone (a ticket id, a name) never sees one that carries no
 * credential.
 *
 * <p>The authority here allows everything and counts what it is asked; with the credential missing
 * or blank, it must not be asked at all.
 */
@SpringBootTest(
    properties = {"memory.server.erasure.enabled=true", "memory.server.facts.enabled=false"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ErasureCredentialRequiredHttpTest {

  static final AtomicInteger ASKED = new AtomicInteger();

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

    /** Allows anything it is asked, and counts the asking. */
    @Bean
    @Primary
    ErasureAuthority permissiveAuthority() {
      return request -> {
        ASKED.incrementAndGet();
        return new ErasureAuthority.Decision.Allowed("ticket-system");
      };
    }
  }

  @Autowired private MockMvc mvc;

  @BeforeEach
  void reset() {
    ASKED.set(0);
  }

  private static String body(String subject) {
    return """
        {"tenantId":"acme","subjectId":"%s","requestId":"DSAR-B-%s","issuedBy":"dpo@acme",\
        "confirmSegment":"acme/%s","dryRun":false}"""
        .formatted(subject, subject, subject);
  }

  @Test
  void anErasureWithoutTheCredentialIsRefusedBeforeTheAuthorityIsAsked() throws Exception {
    mvc.perform(
            post("/api/v1/admin/erasure")
                .contentType(MediaType.APPLICATION_JSON)
                .content(body("nell")))
        .andExpect(status().isForbidden());
    mvc.perform(
            post("/api/v1/admin/erasure")
                .header("X-Erasure-Credential", "  ")
                .contentType(MediaType.APPLICATION_JSON)
                .content(body("nell")))
        .andExpect(status().isForbidden());
    assertThat(ASKED).hasValue(0);

    // The control: with a credential, the authority decides (and this one allows).
    mvc.perform(
            post("/api/v1/admin/erasure")
                .header("X-Erasure-Credential", "anything")
                .contentType(MediaType.APPLICATION_JSON)
                .content(body("nell")))
        .andExpect(status().isOk());
    assertThat(ASKED).hasValue(1);
  }

  @Test
  void theStatusRouteWithoutTheCredentialAnswersAsForAnUnknownRequest() throws Exception {
    mvc.perform(
            get("/api/v1/admin/erasure/DSAR-B-none")
                .param("tenantId", "acme")
                .param("subjectId", "nell"))
        .andExpect(status().isNotFound());
    assertThat(ASKED).hasValue(0);
  }
}
