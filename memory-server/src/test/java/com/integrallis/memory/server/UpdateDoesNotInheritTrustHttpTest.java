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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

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
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * {@code PUT /api/v1/memories/{type}/{id}} writes text the writer chooses. Before the #515 review
 * it copied the old version's {@code trust} and {@code verified} onto it, so a plain writer could
 * put its own text at a source's AUTHORITATIVE trust, or under a verification an auditor made of
 * other text (#474's class). New text takes the trust the request's credential earns and no
 * verification; the same text re-stored keeps both. Digests: SHA-256 of "e2e-crm-secret" and
 * "e2e-verifier-secret".
 */
@SpringBootTest(
    properties = {
      "memory.server.facts.enabled=false",
      "memory.server.trust.authoritative=crm-export",
      "memory.server.trust.corroborated=auditor",
      "memory.server.trust.untrusted=web-scrape",
      "memory.server.trust.credentials="
          + "0ce768ded7437e984cabe3079e40e0e81936f479421bf26670cb40fc1a8d5627:source:*:crm-export,"
          + "4ca29f640853d931951ad67069b763066884f6c420839f6659d4307962ac6697:verifier:*:auditor"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
class UpdateDoesNotInheritTrustHttpTest {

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

  private static final ObjectMapper JSON = new ObjectMapper();

  @Autowired private MockMvc mvc;

  private JsonNode send(
      MockHttpServletRequestBuilder request, String user, String text, String credential)
      throws Exception {
    return send(request, user, text, credential, null);
  }

  private JsonNode send(
      MockHttpServletRequestBuilder request,
      String user,
      String text,
      String credential,
      String source)
      throws Exception {
    var body = new LinkedHashMap<String, Object>();
    if (source != null) {
      body.put("source", source);
    }
    body.put("text", text);
    body.put("memoryType", "semantic");
    body.put("userId", user);
    body.put("namespace", "acme");
    body.put("authority", "HUMAN");
    request =
        request.contentType(MediaType.APPLICATION_JSON).content(JSON.writeValueAsString(body));
    if (credential != null) {
      request = request.header("X-Trust-Credential", credential);
    }
    var response = mvc.perform(request).andReturn().getResponse();
    var tree = JSON.readTree(response.getContentAsString());
    ((tools.jackson.databind.node.ObjectNode) tree).put("status", response.getStatus());
    return tree;
  }

  @Test
  void aPlainWritersNewTextDoesNotInheritAuthoritativeTrust() throws Exception {
    var created =
        send(post("/api/v1/memories"), "ivy", "Ivy's manager is Priya Raman.", "e2e-crm-secret");
    assertThat(created.path("data").path("metadata").path("trust").asString())
        .isEqualTo("AUTHORITATIVE");
    var id = created.path("data").path("id").asString();

    var updated =
        send(put("/api/v1/memories/semantic/" + id), "ivy", "Ivy's manager is Mallory.", null);
    assertThat(updated.path("status").asInt()).isEqualTo(200);
    assertThat(updated.path("data").path("metadata").path("trust").asString())
        .as("a plain writer's text")
        .isEqualTo("REPORTED");
  }

  @Test
  void theSourcesOwnCredentialKeepsItsTrustOnNewText() throws Exception {
    var created =
        send(post("/api/v1/memories"), "ian", "Ian's manager is Priya Raman.", "e2e-crm-secret");
    var id = created.path("data").path("id").asString();
    var updated =
        send(
            put("/api/v1/memories/semantic/" + id),
            "ian",
            "Ian's manager is Tom.",
            "e2e-crm-secret");
    assertThat(updated.path("data").path("metadata").path("trust").asString())
        .isEqualTo("AUTHORITATIVE");
  }

  @Test
  void anotherTextsVerificationDoesNotCarryToNewText() throws Exception {
    var created = send(post("/api/v1/memories"), "zed", "Zed's badge is 1234.", null);
    var id = created.path("data").path("id").asString();
    var verify =
        mvc.perform(
                post("/api/v1/audit/verify")
                    .header("X-Trust-Credential", "e2e-verifier-secret")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(
                        JSON.writeValueAsString(
                            Map.of(
                                "tenantId",
                                "acme",
                                "subjectId",
                                "zed",
                                "memoryId",
                                id,
                                "at",
                                "2099-01-01T00:00:00Z",
                                "conferred",
                                "CORROBORATED"))))
            .andReturn()
            .getResponse();
    assertThat(verify.getStatus()).isEqualTo(200);

    var updated = send(put("/api/v1/memories/semantic/" + id), "zed", "Zed's badge is 9999.", null);
    var metadata = updated.path("data").path("metadata");
    assertThat(metadata.path("trust").asString()).isEqualTo("REPORTED");
    assertThat(metadata.has("verified")).as("the auditor never checked this text").isFalse();
  }

  /**
   * #529: a record below REPORTED is quarantined (an UNTRUSTED source's, held for review). New text
   * written over it keeps the lower of its trust and what the request earns, so a plain writer's
   * PUT cannot release it at REPORTED.
   */
  @Test
  void aPlainWritersNewTextOverAnUntrustedRecordStaysUntrusted() throws Exception {
    var created =
        send(post("/api/v1/memories"), "una", "Una's flight is at 9.", null, "web-scrape");
    assertThat(created.path("data").path("metadata").path("trust").asString())
        .isEqualTo("UNTRUSTED");
    var id = created.path("data").path("id").asString();

    var updated =
        send(put("/api/v1/memories/semantic/" + id), "una", "Una's flight is at 10.", null);
    assertThat(updated.path("status").asInt()).isEqualTo(200);
    assertThat(updated.path("data").path("metadata").path("trust").asString())
        .as("new text over an UNTRUSTED record keeps the lower trust")
        .isEqualTo("UNTRUSTED");
  }

  /** #529: even a source's own credential does not lift an UNTRUSTED record by rewriting it. */
  @Test
  void aSourcesCredentialDoesNotReleaseAnUntrustedRecord() throws Exception {
    var created = send(post("/api/v1/memories"), "uri", "Uri's desk is 4B.", null, "web-scrape");
    var id = created.path("data").path("id").asString();

    var updated =
        send(put("/api/v1/memories/semantic/" + id), "uri", "Uri's desk is 5C.", "e2e-crm-secret");
    assertThat(updated.path("status").asInt()).isEqualTo(200);
    var metadata = updated.path("data").path("metadata");
    assertThat(metadata.path("trust").asString()).isEqualTo("UNTRUSTED");
    assertThat(metadata.has("trustRaisedBy")).as("nothing raised it").isFalse();
  }
}
