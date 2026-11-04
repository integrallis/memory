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
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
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
import tools.jackson.databind.ObjectMapper;

/**
 * #193 under agent isolation (#83): the as-of read and the projection answer an agent with only
 * what that agent may read. With agent memories private and no grant, another agent working for the
 * same user sees none of the owning agent's memories on either route, at any instant.
 */
@SpringBootTest(properties = "memory.server.isolation.agent-private=true")
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AsOfAndProjectionIsolationHttpTest {

  @TestConfiguration
  static class Toys {
    @Bean
    Embedder embedder() {
      return new Embedder() {
        @Override
        public float[] embed(String text) {
          return new float[] {1, 0, 0, 0, 0, 0, 0, 0};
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

  private String plannerWrites(String user, String text) throws Exception {
    var body =
        Map.of(
            "userId", user,
            "agentId", "planner",
            "memoryType", "semantic",
            "authority", "AGENT",
            "text", text,
            "subject", "rollback-plan",
            "predicate", "location",
            "occurredAt", "2026-01-01T00:00:00Z");
    var response =
        mvc.perform(
                post("/api/v1/memories")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsString(body)))
            .andExpect(status().isCreated())
            .andReturn()
            .getResponse()
            .getContentAsString();
    return json.readTree(response).path("data").path("id").asString();
  }

  @Test
  void anotherAgentReadsNoneOfItAsOfAnyInstant() throws Exception {
    plannerWrites("iso2-dana", "Planner: the rollback plan is in the runbook, section 4.");

    for (var axis : new String[] {"validAt", "knownAt"}) {
      for (var agent : new String[] {"planner", "reviewer"}) {
        var expected = agent.equals("planner") ? 1 : 0;
        mvc.perform(
                post("/api/v1/memories/search")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(
                        json.writeValueAsString(
                            Map.of(
                                "userId",
                                "iso2-dana",
                                "agentId",
                                agent,
                                "query",
                                "rollback plan runbook",
                                axis,
                                "2999-01-01T00:00:00Z"))))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data", hasSize(expected)));
        mvc.perform(
                get("/api/v1/records")
                    .param("userId", "iso2-dana")
                    .param("agentId", agent)
                    .param(axis, "2999-01-01T00:00:00Z"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data", hasSize(expected)));
      }
    }
  }

  @Test
  void anotherAgentsProjectionLeavesItOut() throws Exception {
    var id = plannerWrites("iso2-kim", "Planner: the deploy freeze starts Thursday.");

    mvc.perform(get("/api/v1/projection").param("userId", "iso2-kim").param("agentId", "planner"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data[*].path", hasItem(id + ".md")));
    mvc.perform(
            get("/api/v1/projection/" + id + ".md")
                .param("userId", "iso2-kim")
                .param("agentId", "planner"))
        .andExpect(status().isOk())
        .andExpect(content().string(containsString("deploy freeze")));

    mvc.perform(get("/api/v1/projection").param("userId", "iso2-kim").param("agentId", "reviewer"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data[*].path", not(hasItem(id + ".md"))))
        .andExpect(content().string(not(containsString("deploy freeze"))));
    mvc.perform(
            get("/api/v1/projection/MEMORY.md")
                .param("userId", "iso2-kim")
                .param("agentId", "reviewer"))
        .andExpect(status().isOk())
        .andExpect(content().string(not(containsString(id))));
    mvc.perform(
            get("/api/v1/projection/" + id + ".md")
                .param("userId", "iso2-kim")
                .param("agentId", "reviewer"))
        .andExpect(status().isNotFound());
  }
}
