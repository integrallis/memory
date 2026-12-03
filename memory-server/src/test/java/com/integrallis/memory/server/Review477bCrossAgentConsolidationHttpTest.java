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
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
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
 * Review of PR #477 at c1c95c96: per-agent consolidation tiers. Two agents and the user write
 * interleaved into one segment; no summary may derive from more than one owner's records, and no
 * agent may read a summary of another agent's or the user's records.
 *
 * <p>Measured at c1c95c96: it fails before reaching the leak checks. Every tier numbers its
 * summaries from the same counter-ids (Consolidation.unusedId: sum-s1, sum-a1, sum-g..), and
 * unusedId probes them with backend.get, which is Memory.get as the tier's principal. Once one tier
 * has written sum-s1, the next tier's probe throws "principal beta may not read another agent's
 * memory sum-s1 without a grant". The cadence swallows it (consolidationFailures), and the user's
 * POST /consolidate answers 403 "principal consolidation may not read another agent's memory
 * sum-s5". So under agent privacy, only the first tier in a segment ever consolidates.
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
class Review477bCrossAgentConsolidationHttpTest {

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

  private String write(String agent, String text) throws Exception {
    var body = new HashMap<String, Object>();
    body.put("userId", "xa");
    body.put("memoryType", "semantic");
    body.put("text", text);
    body.put("authority", agent == null ? "HUMAN" : "AGENT");
    if (agent != null) body.put("agentId", agent);
    var answer =
        mvc.perform(
                post("/api/v1/memories")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsString(body)))
            .andExpect(status().isCreated())
            .andReturn()
            .getResponse()
            .getContentAsString();
    return json.readTree(answer).path("data").path("id").asText();
  }

  @Test
  void noSummaryMixesOwnersAndNoAgentReadsAnothersSummary() throws Exception {
    var owner = new HashMap<String, String>();
    for (var i = 0; i < 6; i++) {
      owner.put(write("alpha", "ALPHA secret " + i + " about the merger."), "alpha");
      owner.put(write("beta", "BETA secret " + i + " about the audit."), "beta");
      owner.put(write(null, "USER secret " + i + " about the house."), "user");
    }
    mvc.perform(
            post("/api/v1/memories/consolidate")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("userId", "xa"))))
        .andExpect(status().isOk());

    var listed =
        json.readTree(
            mvc.perform(get("/api/v1/records").param("userId", "xa"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString());
    var summaries = 0;
    for (var record : listed.path("data")) {
      var text = record.path("text").asText();
      if (!text.startsWith("SUMMARY<")) continue;
      summaries++;
      Set<String> kinds = new HashSet<>();
      if (text.contains("ALPHA")) kinds.add("alpha");
      if (text.contains("BETA")) kinds.add("beta");
      if (text.contains("USER")) kinds.add("user");
      assertThat(kinds).as("owners restated by summary %s", text).hasSizeLessThanOrEqualTo(1);
    }
    assertThat(summaries).as("summaries derived").isPositive();

    for (var agent : new String[] {"alpha", "beta"}) {
      var other = agent.equals("alpha") ? "BETA" : "ALPHA";
      var seen =
          mvc.perform(get("/api/v1/records").param("userId", "xa").param("agentId", agent))
              .andExpect(status().isOk())
              .andReturn()
              .getResponse()
              .getContentAsString();
      // Changed from the review's version: under agent privacy an agent reads the user's own
      // memories by design (docs/agent-isolation.md, the "no agent (the user's own memory)" row),
      // so "USER secret" is visible to both agents. What must hold is that neither reads the other
      // agent's records, nor any summary restating them.
      assertThat(seen).as("records %s can read", agent).doesNotContain(other);
    }
  }
}
