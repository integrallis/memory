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
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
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

/** #83 over HTTP: a required agent component, agent isolation, a capped grant, /config. */
@SpringBootTest(
    properties = {
      "memory.server.isolation.require-agent=true",
      "memory.server.isolation.agent-private=true",
      "memory.server.isolation.grants=coder>planner:1"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AgentIsolationHttpTest {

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

  private org.springframework.test.web.servlet.ResultActions send(
      String path, Map<String, Object> body) throws Exception {
    return mvc.perform(
        post(path).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)));
  }

  private long plannerHitsFor(String agent) throws Exception {
    var body =
        mvc.perform(
                post("/api/v1/memories/search")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(
                        json.writeValueAsString(
                            Map.of(
                                "query",
                                "deploy",
                                "userId",
                                "iso-jordan",
                                "agentId",
                                agent,
                                "limit",
                                10))))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
    var count = 0L;
    for (var hit : json.readTree(body).path("data")) {
      if (hit.path("text").asString().startsWith("Planner")) {
        count++;
      }
    }
    return count;
  }

  @Test
  void aWriteWithoutAnAgentIsRefusedWhenThePolicyRequiresOne() throws Exception {
    send(
            "/api/v1/memories",
            Map.of(
                "userId",
                "iso-jordan",
                "memoryType",
                "semantic",
                "text",
                "No agent.",
                "authority",
                "HUMAN"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error", containsString("agent")));
  }

  @Test
  void anotherAgentReadsOnlyThroughAGrantAndOnlyUpToItsCap() throws Exception {
    for (var text :
        new String[] {"Planner: deploy on Friday.", "Planner: deploy freeze Thursday."}) {
      send(
              "/api/v1/memories",
              Map.of(
                  "userId",
                  "iso-jordan",
                  "agentId",
                  "planner",
                  "memoryType",
                  "semantic",
                  "text",
                  text,
                  "authority",
                  "AGENT"))
          .andExpect(status().isCreated());
    }

    assertThat(plannerHitsFor("planner")).as("the owner sees its own").isEqualTo(2);
    assertThat(plannerHitsFor("coder")).as("granted, capped at 1").isEqualTo(1);
    assertThat(plannerHitsFor("reviewer")).as("no grant").isZero();
  }

  private String storeAsPlanner(String text) throws Exception {
    var body =
        send(
                "/api/v1/memories",
                Map.of(
                    "userId",
                    "iso-dana",
                    "agentId",
                    "planner",
                    "memoryType",
                    "semantic",
                    "text",
                    text,
                    "authority",
                    "AGENT"))
            .andExpect(status().isCreated())
            .andReturn()
            .getResponse()
            .getContentAsString();
    return json.readTree(body).path("data").path("id").asString();
  }

  @Test
  void getUpdateDeleteAndTheToolsHoldTheSameLineAsSearch() throws Exception {
    var id = storeAsPlanner("Planner: the rollback plan is in the runbook.");
    var path = "/api/v1/memories/semantic/" + id;

    mvc.perform(get(path).param("userId", "iso-dana").param("agentId", "planner"))
        .andExpect(status().isOk());
    mvc.perform(get(path).param("userId", "iso-dana").param("agentId", "coder"))
        .andExpect(status().isOk());
    // #469 review (superseding #83's 403): a memory the agent may not read answers as a missing id.
    mvc.perform(get(path).param("userId", "iso-dana").param("agentId", "reviewer"))
        .andExpect(status().isNotFound());
    // #175: the same agent acting for another user, or for no user, never reaches this segment.
    mvc.perform(get(path).param("userId", "iso-jordan").param("agentId", "planner"))
        .andExpect(status().isNotFound());
    mvc.perform(get(path).param("agentId", "planner")).andExpect(status().isBadRequest());
    mvc.perform(delete(path).param("userId", "iso-jordan").param("agentId", "planner"))
        .andExpect(status().isNotFound());

    mvc.perform(
            put(path)
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Map.of(
                            "userId",
                            "iso-dana",
                            "agentId",
                            "coder",
                            "memoryType",
                            "semantic",
                            "text",
                            "Coder: no rollback plan.",
                            "authority",
                            "AGENT"))))
        .andExpect(status().isForbidden());
    // #469 review: a write to a memory the agent may not read answers as for a missing id.
    mvc.perform(delete(path).param("userId", "iso-dana").param("agentId", "reviewer"))
        .andExpect(status().isNotFound());

    var tool =
        mvc.perform(
                post("/api/v1/memories/tools/memory_get")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(
                        json.writeValueAsString(
                            Map.of("userId", "iso-dana", "agentId", "reviewer", "memoryId", id))))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
    assertThat(json.readTree(tool).path("data").asString())
        .isEqualTo("No such memory.")
        .doesNotContain("rollback");

    mvc.perform(delete(path).param("userId", "iso-dana").param("agentId", "planner"))
        .andExpect(status().isOk());
  }

  @Test
  void configReportsTheIsolationPolicy() throws Exception {
    mvc.perform(get("/api/v1/config"))
        .andExpect(
            jsonPath(
                "$.data.isolationPolicy",
                is(
                    "requireAgent=true requireSession=false agentPrivate=true grants=coder>planner:1")));
  }
}
