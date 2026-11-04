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
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.Embedder;
import java.util.HashMap;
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
 * Agent privacy holds on the derived records the claim graph builds (#83): under {@code
 * agent-private} a trunk rebuilt for the user must not carry one agent's private claim to another
 * agent. The claim itself is withheld from the other agent; the trunk narrating it must be too.
 */
@SpringBootTest(
    properties = {
      "memory.server.facts.enabled=false",
      "memory.server.isolation.agent-private=true"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
class TrunkAgentPrivacyHttpTest {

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

  private ResultActions send(String path, Map<String, ?> body) throws Exception {
    return mvc.perform(
        post(path).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)));
  }

  private void claim(String agent, String text, String subject, String predicate, String object)
      throws Exception {
    var body = new HashMap<String, Object>();
    body.put("userId", "tp-dana");
    body.put("memoryType", "semantic");
    body.put("authority", "AGENT");
    body.put("text", text);
    body.put("subject", subject);
    body.put("predicate", predicate);
    body.put("object", object);
    if (agent != null) {
      body.put("agentId", agent);
    }
    send("/api/v1/memories", body).andExpect(status().isCreated());
  }

  private String searchAs(String agent, String query, String type) throws Exception {
    var body = new HashMap<String, Object>();
    body.put("userId", "tp-dana");
    body.put("agentId", agent);
    body.put("query", query);
    body.put("limit", 20);
    if (type != null) {
      body.put("memoryType", type);
    }
    return send("/api/v1/memories/search", body)
        .andExpect(status().isOk())
        .andReturn()
        .getResponse()
        .getContentAsString();
  }

  @Test
  void aTrunkDoesNotCarryOneAgentsPrivateClaimToAnother() throws Exception {
    claim(null, "Igor of Kiev married Olga of Kiev.", "igor-of-kiev", "spouse", "Olga of Kiev");
    claim("planner", "Olga of Kiev died in Rodez.", "olga-of-kiev", "death-place", "Rodez");

    // The control: the claim itself is withheld from another agent.
    assertThat(searchAs("coder", "Olga of Kiev died in Rodez", null)).doesNotContain("Rodez");

    send("/api/v1/memories/trunks", Map.of("userId", "tp-dana")).andExpect(status().isOk());

    assertThat(searchAs("coder", "where did the spouse of Igor of Kiev die Rodez", "trunk"))
        .doesNotContain("Rodez");
  }

  @Test
  void aWalkAsAnAgentDoesNotFollowAnotherAgentsPrivateClaim() throws Exception {
    claim(null, "Ivan of Kiev married Olga of Kiev.", "ivan-of-kiev", "spouse", "Olga of Kiev");
    claim("planner", "Olga of Kiev was born in Pskov.", "olga-of-kiev", "birth-place", "Pskov");

    var walked =
        send(
                "/api/v1/memories/walk",
                Map.of("userId", "tp-dana", "agentId", "coder", "query", "Ivan of Kiev"))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();

    assertThat(walked).contains("Olga of Kiev").doesNotContain("Pskov");
  }
}
