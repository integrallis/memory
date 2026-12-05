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

import com.integrallis.memory.api.inference.Embedder;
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
 * An OKF import takes the trust the deployment gives the source {@code okf-import} (#454 review).
 * When that trust is above REPORTED, only the {@code okf-import} credential may import, so a writer
 * holding the server token cannot raise trust by importing (#504 review, owner decision "restrict
 * first"). The digest is SHA-256 of "e2e-okf-secret".
 */
@SpringBootTest(
    properties = {
      "memory.server.trust.authoritative=okf-import",
      "memory.server.trust.credentials=c27417ea23084fcb1949fad3b9a58f3a248666a0089f36d245fb94cb8015957d:source:*:okf-import"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
class OkfTrustedImportHttpTest {

  @TestConfiguration
  static class Toys {
    @Bean
    Embedder embedder() {
      return new OkfHttpTest.Toys().embedder();
    }
  }

  private static final ObjectMapper JSON = new ObjectMapper();

  @Autowired private MockMvc mvc;

  private org.springframework.test.web.servlet.ResultActions importAs(
      String user, String credential) throws Exception {
    var body = new LinkedHashMap<String, Object>();
    body.put("userId", user);
    body.put("namespace", "acme");
    body.put(
        "files",
        Map.of(
            "note.md",
            "---\ntype: Note\ntitle: Note\n---\n\nImported from the system of record.\n"));
    var request =
        post("/api/v1/okf/import")
            .contentType(MediaType.APPLICATION_JSON)
            .content(JSON.writeValueAsString(body));
    if (credential != null) {
      request = request.header("X-Trust-Credential", credential);
    }
    return mvc.perform(request);
  }

  private int records(String user) throws Exception {
    var body =
        mvc.perform(get("/api/v1/records").param("userId", user).param("namespace", "acme"))
            .andReturn()
            .getResponse()
            .getContentAsString();
    return JSON.readTree(body).path("data").size();
  }

  @Test
  void aPlainWriterCannotImportAtTheImportsRaisedTrust() throws Exception {
    importAs("plain", null).andExpect(status().isForbidden());
    assertThat(records("plain")).as("nothing imported").isZero();
  }

  @Test
  void theImportsOwnCredentialImportsAtItsTrust() throws Exception {
    importAs("credentialed", "e2e-okf-secret").andExpect(status().isOk());
    var body =
        mvc.perform(
                get("/api/v1/records").param("userId", "credentialed").param("namespace", "acme"))
            .andReturn()
            .getResponse()
            .getContentAsString();
    assertThat(JSON.readTree(body).path("data").path(0).path("metadata").path("trust").asString())
        .isEqualTo("AUTHORITATIVE");
  }
}
