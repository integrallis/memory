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

import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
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
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.ObjectMapper;

/**
 * #193: an invalidation event names its claims by the same keys a claim is stored under. The
 * subject is keyed by {@code ClaimSubject.key} and a literal predicate by the server's {@code
 * PredicateResolver}, so an event spelled as a person writes it closes the claim stored in keyed
 * form. A pattern ({@code *}) is matched as written against the stored keys.
 */
@SpringBootTest(properties = "memory.server.events.enabled=true")
@AutoConfigureMockMvc
@ActiveProfiles("test")
class EventKeyingHttpTest {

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

  private ResultActions send(String path, Map<String, Object> body) throws Exception {
    return mvc.perform(
        post(path).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)));
  }

  private String claim(String user, String text, String subject, String predicate)
      throws Exception {
    var body = new LinkedHashMap<String, Object>();
    body.put("userId", user);
    body.put("memoryType", "semantic");
    body.put("authority", "HUMAN");
    body.put("text", text);
    body.put("subject", subject);
    body.put("predicate", predicate);
    var response =
        send("/api/v1/memories", body)
            .andExpect(status().isCreated())
            .andReturn()
            .getResponse()
            .getContentAsString();
    return json.readTree(response).path("data").path("id").asString();
  }

  private ResultActions event(String user, String subject, String predicate) throws Exception {
    return send(
        "/api/v1/events",
        Map.of(
            "userId",
            user,
            "source",
            "ci",
            "subject",
            subject,
            "predicate",
            predicate,
            "reason",
            "SUPERSEDED",
            "authority",
            "HOOK"));
  }

  @Test
  void anEventSpelledAsAPersonWritesItClosesTheKeyedClaim() throws Exception {
    var owner = claim("ev-key", "Billing owns payments.", "payments-service", "owner");

    event("ev-key", "Payments Service", "Owner")
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data", contains(owner)));
    // Closed once: a replay in yet another spelling matches nothing still open.
    event("ev-key", "  PAYMENTS   service ", "OWNER")
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data", hasSize(0)));
  }

  @Test
  void aPatternMatchesTheStoredKeysAsWritten() throws Exception {
    var from = claim("ev-pat", "Deployed from release-7.", "Payments Service", "deployed-from");
    claim("ev-pat", "Owned by billing.", "payments-service", "owner");

    // The subject is still keyed; the pattern is matched literally against keyed predicates.
    event("ev-pat", "Payments-Service", "deployed-*")
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data", contains(from)));
    event("ev-pat", "payments-service", "OWN*")
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data", hasSize(0)));
  }
}
