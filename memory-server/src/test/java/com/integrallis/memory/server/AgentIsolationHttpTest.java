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
