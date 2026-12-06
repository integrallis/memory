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
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.facade.Memory;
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
 * #613 over REST, with agent memories private: the coder saying, in its own session, the same words
 * the planner said and promoted must not replace the planner's private record. A promoted turn's id
 * was derived from the segment and the text, never the agent, and the store keys a record by its
 * segment and id, so the coder's promotion was stored over the planner's record and the planner
 * could no longer read it. The coder's promotion must not be refused either: a refusal would tell
 * the coder that another agent had said the same thing.
 */
@SpringBootTest(
    properties = {
      "memory.server.facts.enabled=false",
      "memory.server.isolation.agent-private=true"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
class HiddenIdCollisionHttpTest {

  @TestConfiguration
  static class Toys {
    @Bean
    Embedder embedder() {
      return new OkfHttpTest.Toys().embedder();
    }
  }

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String USER = "collide-dana";

  @Autowired private MockMvc mvc;
  @Autowired private Memory memory;

  private void say(String session, String agent, String text) throws Exception {
    mvc.perform(
            post("/api/v1/sessions/" + session + "/messages")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    JSON.writeValueAsString(
                        Map.of("userId", USER, "agentId", agent, "role", "user", "content", text))))
        .andExpect(status().isCreated());
    mvc.perform(
            post("/api/v1/sessions/" + session + "/promote")
                .param("userId", USER)
                .param("agentId", agent))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.promoted").value(1));
  }

  private String search(String agent) throws Exception {
    return mvc.perform(
            post("/api/v1/memories/search")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    JSON.writeValueAsString(
                        Map.of(
                            "userId",
                            USER,
                            "agentId",
                            agent,
                            "query",
                            "When do we ship?",
                            "limit",
                            5))))
        .andExpect(status().isOk())
        .andReturn()
        .getResponse()
        .getContentAsString();
  }

  @Test
  void theCoderPromotingThePlannersWordsLeavesThePlannersPrivateRecordInPlace() throws Exception {
    say("plan", "planner", "Ship on Friday.");
    var found = JSON.readTree(search("planner")).path("data");
    assertThat(found.size()).isEqualTo(1);
    var plannerId = found.get(0).path("id").asString();
    var type = found.get(0).path("memoryType").asString();

    say("code", "coder", "Ship on Friday.");

    mvc.perform(
            get("/api/v1/memories/" + type + "/" + plannerId)
                .param("userId", USER)
                .param("agentId", "planner"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.text").value(found.get(0).path("text").asString()));
    var stored = memory.engine().get(MemoryScope.of("default", USER), plannerId).orElseThrow();
    assertThat(stored.scope().agentId()).hasValue("planner");
    assertThat(stored.validity().isOpenValidity()).isTrue();
    // Each agent reads one record of its own: the planner's survived, the coder's was written.
    assertThat(JSON.readTree(search("planner")).path("data").size()).isEqualTo(1);
    var coders = JSON.readTree(search("coder")).path("data");
    assertThat(coders.size()).isEqualTo(1);
    assertThat(coders.get(0).path("id").asString()).isNotEqualTo(plannerId);
  }
}
