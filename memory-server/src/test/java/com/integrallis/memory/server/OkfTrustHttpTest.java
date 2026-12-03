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
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.Embedder;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.ObjectMapper;

/**
 * Review of #454: trust is assigned by the receiver. An imported concept, and every verification
 * its bundle carries, take the trust the server's TrustPolicy gives the source {@code okf-import}
 * (here declared untrusted), never the CORROBORATED the import used to confer on any {@code by}.
 */
@SpringBootTest(properties = "memory.server.trust.untrusted=okf-import")
@AutoConfigureMockMvc
@ActiveProfiles("test")
class OkfTrustHttpTest {

  @TestConfiguration
  static class Toys {
    @Bean
    Embedder embedder() {
      return new OkfHttpTest.Toys().embedder();
    }
  }

  @Autowired private MockMvc mvc;

  @Test
  void anImportedVerificationConfersThePolicysTrustForTheImport() throws Exception {
    var note =
        "---\ntype: Note\ntitle: Note\nverified:\n  - { by: human/riley, at: 2026-02-01T00:00:00Z }\n"
            + "---\n\nVouched for by a line in the bundle.\n";
    OkfHttpTest.importInto(mvc, "trust-import", Map.of("note.md", note)).andExpect(status().isOk());

    var body =
        mvc.perform(
                get("/api/v1/records").param("userId", "trust-import").param("namespace", "acme"))
            .andReturn()
            .getResponse()
            .getContentAsString();
    var metadata = new ObjectMapper().readTree(body).path("data").path(0).path("metadata");
    assertThat(metadata.path("trust").asString()).isEqualTo("UNTRUSTED");
    assertThat(metadata.path("verified").asString())
        .contains("UNTRUSTED")
        .doesNotContain("CORROBORATED");
  }
}
