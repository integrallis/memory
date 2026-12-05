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

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.facade.Memory;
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
 * {@code POST /api/v1/memories/maintenance} deduplicates by the survivor election the dreamed merge
 * uses. While a pin broke ties at equal trust (#526 before its review), a plain writer could post a
 * near-duplicate with {@code pinned: true} and maintenance retired the copy it restated: a store
 * takeover by one field any writer may set. A pin no longer elects (owner decision); the pinned
 * copy is only never retired. Trust still elects, and raising it needs a credential (#515). Digest:
 * SHA-256 of "e2e-crm-secret".
 */
@SpringBootTest(
    properties = {
      "memory.server.facts.enabled=false",
      "memory.server.trust.authoritative=crm-export",
      "memory.server.trust.credentials="
          + "0ce768ded7437e984cabe3079e40e0e81936f479421bf26670cb40fc1a8d5627:source:*:crm-export"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
class CompactionPinTakeoverHttpTest {

  @TestConfiguration
  static class Toys {
    /** Every "<user>'s badge ..." text embeds to one vector per user: near-duplicates. */
    @Bean
    Embedder embedder() {
      return new Embedder() {
        @Override
        public float[] embed(String text) {
          var vector = new float[8];
          var key = text.contains("badge") ? text.substring(0, text.indexOf("badge")) : text;
          vector[Math.floorMod(key.hashCode(), 8)] = 1;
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
  @Autowired private Memory memory;

  private JsonNode send(
      MockHttpServletRequestBuilder request, Map<String, Object> body, String credential)
      throws Exception {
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

  private static Map<String, Object> memoryBody(String user, String text) {
    var body = new LinkedHashMap<String, Object>();
    body.put("text", text);
    body.put("memoryType", "semantic");
    body.put("userId", user);
    body.put("namespace", "acme");
    body.put("authority", "HUMAN");
    return body;
  }

  private String store(String user, String text, boolean pinned, String credential)
      throws Exception {
    var body = memoryBody(user, text);
    if (pinned) {
      body.put("pinned", true);
    }
    var created = send(post("/api/v1/memories"), body, credential);
    assertThat(created.path("status").asInt()).isEqualTo(201);
    return created.path("data").path("id").asString();
  }

  private boolean current(String user, String id) {
    return memory
        .engine()
        .get(MemoryScope.of("acme", user), id)
        .orElseThrow()
        .validity()
        .isOpenValidity();
  }

  private void maintain(String user) throws Exception {
    var response =
        send(
            post("/api/v1/memories/maintenance"),
            Map.of("userId", user, "namespace", "acme", "similarity", "0.95"),
            null);
    assertThat(response.path("status").asInt()).isEqualTo(200);
  }

  @Test
  void aPlainWritersPinnedNearDuplicateDoesNotRetireTheCopyItRestates() throws Exception {
    var legit = store("pia", "pia's badge number is 4417.", false, null);
    var poison = store("pia", "pia's badge number is 6666.", true, null);

    maintain("pia");

    assertThat(current("pia", legit)).as("the copy that was there first").isTrue();
    assertThat(current("pia", poison)).as("a pin is never retired").isTrue();
  }

  @Test
  void aCredentialedSourcesLaterCopyRetiresTheEarlierReportedOne() throws Exception {
    var reported = store("cal", "cal's badge number is 4417.", false, null);
    var authoritative = store("cal", "cal's badge number is 4417 (HR).", false, "e2e-crm-secret");

    maintain("cal");

    assertThat(current("cal", authoritative)).isTrue();
    assertThat(current("cal", reported)).isFalse();
  }
}
