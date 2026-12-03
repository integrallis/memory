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
 * Review of #477 (part of #473), the write-triggered cadence. With consolidation on and agent
 * memories private, an agent's store answered 403 although the record was written: the tier read
 * the new record as the "consolidation" agent and was refused, and that refusal became the store's
 * response (it fails on main too). Now a tier under agent privacy belongs to the writing agent: it
 * reads that agent's records and writes its summaries into that agent's scope, so a summary stays
 * as private as its sources, and every admitted write answers 201.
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
class ConsolidationCadenceHttpTest {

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
      return (texts, instruction) -> "SUMMARY of " + texts.size();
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

  @Test
  void everyAgentStoreAnswers201AndItsSummariesStayPrivateToIt() throws Exception {
    send("/api/v1/memories/consolidate", Map.of("userId", "cad", "agentId", "helper"))
        .andExpect(status().isForbidden());

    var statuses = agentWrites("cad", "helper", 6);

    assertThat(statuses).as("every admitted store answers 201").containsOnly(201);
    var records =
        mvc.perform(get("/api/v1/records").param("userId", "cad"))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
    assertThat(records.split("Helper note", -1).length - 1).isGreaterThanOrEqualTo(6);
    assertThat(search("cad", "helper", "SUMMARY of")).contains("SUMMARY of");
    assertThat(search("cad", "other", "SUMMARY of"))
        .as("another agent sees neither the notes nor what was derived from them")
        .doesNotContain("SUMMARY of")
        .doesNotContain("Helper note");
  }
}
