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
import java.util.ArrayList;
import java.util.List;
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
 * Review of #477: a write that was admitted is never answered as a failure because consolidation,
 * which runs after it, failed. The store answers 201, and the failure is counted ({@code
 * consolidationFailures} on {@code /api/v1/config}) and logged.
 */
@SpringBootTest(
    properties = {
      "memory.server.facts.enabled=false",
      "memory.server.consolidation.enabled=true",
      "memory.server.consolidation.section-size=2"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ConsolidationFailureHttpTest {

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
      return (texts, instruction) -> {
        throw new IllegalStateException("summarizer unavailable");
      };
    }
  }

  @Autowired private MockMvc mvc;
  private final ObjectMapper json = new ObjectMapper();

  private ResultActions send(String path, Map<String, ?> body) throws Exception {
    return mvc.perform(
        post(path).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)));
  }

  private String search(String user, String agent, String query) throws Exception {
    var body = new java.util.LinkedHashMap<String, Object>();
    body.put("userId", user);
    if (agent != null) {
      body.put("agentId", agent);
    }
    body.put("query", query);
    body.put("limit", 50);
    return send("/api/v1/memories/search", body)
        .andExpect(status().isOk())
        .andReturn()
        .getResponse()
        .getContentAsString();
  }

  private ArrayList<Integer> agentWrites(String user, String agent, int n) throws Exception {
    var statuses = new ArrayList<Integer>();
    for (var i = 0; i < n; i++) {
      send(
              "/api/v1/memories",
              Map.of(
                  "userId",
                  user,
                  "agentId",
                  agent,
                  "memoryType",
                  "semantic",
                  "authority",
                  "AGENT",
                  "text",
                  "Helper note " + i + ": step " + i + " of the deploy is done."))
          .andDo(r -> statuses.add(r.getResponse().getStatus()));
    }
    return statuses;
  }

  private long failures() throws Exception {
    var body =
        mvc.perform(get("/api/v1/config"))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
    var node = json.readTree(body).path("data").path("consolidationFailures");
    assertThat(node.isMissingNode()).as("consolidationFailures on /config").isFalse();
    return node.asLong();
  }

  @Test
  void aFailedConsolidationNeverFailsTheWriteThatTriggeredIt() throws Exception {
    var before = failures();
    var statuses = new ArrayList<Integer>();
    for (var i = 0; i < 4; i++) {
      send(
              "/api/v1/memories",
              Map.of(
                  "userId", "cfail",
                  "memoryType", "semantic",
                  "authority", "HUMAN",
                  "text", "Deploy note " + i + " for the failure test."))
          .andDo(r -> statuses.add(r.getResponse().getStatus()));
    }

    assertThat(statuses).containsOnly(201);
    assertThat(failures()).isGreaterThan(before);
  }

  /**
   * #561: a promotion reaches the tier through the engine's governor, after its admissions, and a
   * tier that fails there neither fails the promotion nor undoes what it admitted.
   */
  @Test
  void aFailedConsolidationNeverFailsThePromotionThatTriggeredIt() throws Exception {
    var before = failures();
    for (var text : List.of("I moved to Lisbon last spring.", "I bought a red bike.")) {
      send(
              "/api/v1/sessions/s1/messages",
              Map.of("userId", "cfail-promote", "role", "user", "content", text))
          .andExpect(status().isCreated());
    }

    var promoted =
        mvc.perform(post("/api/v1/sessions/s1/promote").param("userId", "cfail-promote"))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();

    assertThat(json.readTree(promoted).path("data").path("promoted").asInt()).isEqualTo(2);
    assertThat(search("cfail-promote", null, "Lisbon red bike"))
        .contains("Lisbon")
        .contains("red bike");
    assertThat(failures()).as("the tier was reached, and failed").isGreaterThan(before);
  }
}
