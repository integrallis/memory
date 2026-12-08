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
import com.integrallis.memory.api.inference.Summarizer;
import com.integrallis.memory.facade.Memory;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * #609 over HTTP: a summariser failure while a consolidation tier re-derives a section after a
 * removal is contained. {@code POST /api/v1/memories/maintenance} runs the lifecycle, then
 * deduplication, then the fold; each stage's retirements have committed before the tiers are told,
 * so a tier failure there answered 500 after the lifecycle retirements had landed and skipped the
 * deduplication and the fold. Now the call answers 200 with every stage's report, and the failures
 * are counted ({@code Memory.tierRemovalFailures()}).
 *
 * <p>The summariser fails only for a tier section (the instruction the tier writes sections with),
 * and only once the test turns it off, so the sections exist beforehand and the fold's own summary,
 * written under compaction's instruction, still succeeds.
 */
@SpringBootTest(
    properties = {
      "memory.server.facts.enabled=false",
      "memory.server.consolidation.enabled=true",
      "memory.server.consolidation.section-size=2",
      "memory.server.consolidation.arc-size=50",
      "memory.server.derived.on-source-retired=flag"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
class MaintenanceSurvivesTierFailureHttpTest {

  /** Set to make the summariser fail every tier section it is asked for. */
  static volatile boolean failSections;

  @TestConfiguration
  static class Toys {
    @Bean
    Embedder embedder() {
      return new Embedder() {
        @Override
        public float[] embed(String text) {
          var v = new float[64];
          for (var word : text.toLowerCase(java.util.Locale.ROOT).split("[^a-z0-9]+")) {
            if (!word.isEmpty()) {
              v[Math.floorMod(word.hashCode(), 64)] += 1;
            }
          }
          return v;
        }

        @Override
        public int dimension() {
          return 64;
        }
      };
    }

    @Bean
    Summarizer summarizer() {
      return (texts, instruction) -> {
        if (failSections && instruction.startsWith("Summarize these passages")) {
          throw new IllegalStateException("summarizer unavailable");
        }
        return "SUMMARY<" + String.join(" | ", texts) + ">";
      };
    }
  }

  @Autowired MockMvc mvc;
  @Autowired Memory memory;

  private final ObjectMapper json = new ObjectMapper();

  @AfterEach
  void restore() {
    failSections = false;
  }

  private void remember(String user, String text, String... more) throws Exception {
    var body = new HashMap<String, String>();
    body.putAll(
        Map.of("userId", user, "memoryType", "episodic", "authority", "HUMAN", "text", text));
    for (var i = 0; i + 1 < more.length; i += 2) {
      body.put(more[i], more[i + 1]);
    }
    mvc.perform(
            post("/api/v1/memories")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(body)))
        .andExpect(status().isCreated());
  }

  @Test
  void aSummariserFailureOnARemovalPathNeitherFailsMaintenanceNorSkipsItsStages() throws Exception {
    var user = "tier-fail-maintenance";
    // Two sections: the stale episode beside the bike, the restatements beside each other.
    remember(user, "I moved to Lisbon last spring.", "staleAfter", "2000-01-01");
    remember(user, "I bought a red bike for commuting.");
    remember(user, "I play chess on Fridays.");
    remember(user, "I play chess on Fridays!");
    var removalBefore = memory.tierRemovalFailures();

    failSections = true;
    var response =
        mvc.perform(
                post("/api/v1/memories/maintenance")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(
                        json.writeValueAsString(
                            Map.of(
                                "userId", user,
                                "deduplicate", "true",
                                "consolidateType", "episodic",
                                "olderThanDays", "0",
                                "minimumToFold", "2"))))
            .andReturn()
            .getResponse();

    assertThat(response.getStatus()).as("maintenance status").isEqualTo(200);
    JsonNode report = json.readTree(response.getContentAsString()).path("data");
    assertThat(report.path("stale").asInt()).as("lifecycle retirements").isEqualTo(1);
    assertThat(report.path("deduplication").path("retired").asInt())
        .as("deduplication ran after the failed re-derivation")
        .isEqualTo(1);
    assertThat(report.path("consolidation").path("folded").asInt())
        .as("the fold ran after the failed re-derivations")
        .isGreaterThanOrEqualTo(2);
    assertThat(memory.tierRemovalFailures() - removalBefore)
        .as("removal-path tier failures counted")
        .isPositive();
  }
}
