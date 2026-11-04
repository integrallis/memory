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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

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
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.ObjectMapper;

/**
 * The isolation policy holds on REST working memory as on every other write (#83): with {@code
 * require-agent} a session append that names no agent is refused, one that names an agent opens the
 * agent's session, and under {@code agent-private} another agent cannot read it. Before the fix the
 * session routes wrote through the principal-less operator path, so a session without an agent
 * component was accepted and any agent could read any session (#216).
 */
@SpringBootTest(
    properties = {
      "memory.server.facts.enabled=false",
      "memory.server.isolation.require-agent=true",
      "memory.server.isolation.agent-private=true"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
class SessionIsolationHttpTest {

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

  private ResultActions append(Map<String, String> body) throws Exception {
    return mvc.perform(
        post("/api/v1/sessions/plan/messages")
            .contentType(MediaType.APPLICATION_JSON)
            .content(json.writeValueAsString(body)));
  }

  @Test
  void anAppendNamingNoAgentIsRefusedWhenThePolicyRequiresOne() throws Exception {
    append(Map.of("userId", "iso-jordan", "role", "user", "content", "No agent here."))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error", containsString("agent")));
  }

  @Test
  void anAgentsSessionIsItsOwnAndAnotherAgentCannotReadIt() throws Exception {
    append(
            Map.of(
                "userId",
                "iso-dana",
                "agentId",
                "planner",
                "role",
                "user",
                "content",
                "Planner's private turn."))
        .andExpect(status().isCreated());
    mvc.perform(
            get("/api/v1/sessions/plan").param("userId", "iso-dana").param("agentId", "planner"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.messages[0].content", containsString("Planner's")));
    mvc.perform(get("/api/v1/sessions/plan").param("userId", "iso-dana").param("agentId", "coder"))
        .andExpect(status().isForbidden());
  }
}
