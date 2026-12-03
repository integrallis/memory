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
import com.integrallis.memory.api.inference.Summarizer;
import java.util.HashMap;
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
 * Review of PR #477 at 9ef87003: ConsolidationService.tier keys its cache by segmentKey + "#agent:"
 * + agentId. A userId may contain "#" (MemoryScope refuses only blanks and control characters), so
 * user "xk#agent:bob" writing as no agent and user "xk" with agent "bob" share one cache key, and
 * one segment's admissions are handed to the other segment's tier, which cannot find them
 * (isCurrent reads in its own scope) and drops them silently.
 */
@SpringBootTest(
    properties = {
      "memory.server.facts.enabled=false",
      "memory.server.consolidation.enabled=true",
      "memory.server.consolidation.section-size=2",
      "memory.server.isolation.agent-private=true"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
class Review477cTierKeyCollisionHttpTest {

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

    @Bean
    Summarizer summarizer() {
      return (texts, instruction) -> "SUMMARY<" + String.join(" | ", texts) + ">";
    }
  }

  @Autowired private MockMvc mvc;
  private final ObjectMapper json = new ObjectMapper();

  private void write(String user, String agent, String text) throws Exception {
    var body = new HashMap<String, Object>();
    body.put("userId", user);
    body.put("memoryType", "semantic");
    body.put("text", text);
    body.put("authority", agent == null ? "HUMAN" : "AGENT");
    if (agent != null) body.put("agentId", agent);
    mvc.perform(
            post("/api/v1/memories")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(body)))
        .andExpect(status().isCreated());
  }

  private String records(String user, String agent) throws Exception {
    var request = get("/api/v1/records").param("userId", user);
    if (agent != null) request = request.param("agentId", agent);
    return mvc.perform(request)
        .andExpect(status().isOk())
        .andReturn()
        .getResponse()
        .getContentAsString();
  }

  private long failures() throws Exception {
    var body = mvc.perform(get("/api/v1/config")).andReturn().getResponse().getContentAsString();
    return json.readTree(body).path("data").path("consolidationFailures").asLong();
  }

  @Test
  void twoSegmentsNeverShareATier() throws Exception {
    for (var i = 0; i < 4; i++)
      write("xk#agent:bob", null, "Victim note " + i + " about the lease.");
    for (var i = 0; i < 4; i++) write("xk", "bob", "Bob note " + i + " about the deploy.");
    assertThat(records("xk#agent:bob", null)).as("victim segment").contains("SUMMARY<Victim note");
    assertThat(records("xk", "bob")).as("bob in segment xk").contains("SUMMARY<Bob note");
  }
}
