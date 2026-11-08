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
import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.inference.FactExtractor;
import com.integrallis.memory.api.inference.Summarizer;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.ObjectMapper;

/**
 * #276 over HTTP: every admission that changes what is current reaches the consolidation tier. A
 * claim and its correction stored through REST, by a stated claim (#193), by fact extraction, or by
 * an update ({@code PUT}), leave no current summary carrying the superseded value.
 *
 * <p>The summariser is verbatim, so a summary carries exactly what reached the tier.
 */
@SpringBootTest(
    properties = {
      "memory.server.consolidation.enabled=true",
      "memory.server.consolidation.section-size=2",
      "memory.server.consolidation.arc-size=2"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
class CorrectionsReachTierHttpTest {

  @TestConfiguration
  static class Toys {
    @Bean
    Embedder embedder() {
      return new Embedder() {
        @Override
        public float[] embed(String text) {
          var vector = new float[64];
          vector[Math.floorMod(text.hashCode(), 64)] = 1;
          return vector;
        }

        @Override
        public int dimension() {
          return 64;
        }
      };
    }

    @Bean
    Summarizer summarizer() {
      return (texts, instruction) -> String.join("\n", texts);
    }

    /** Claims from fact extraction, scripted: the only path that sets claim keys from text. */
    @Bean
    @Primary
    FactExtractor scriptedCorrectionExtractor() {
      return text ->
          switch (text) {
            case "Priya joined Initech this spring." ->
                List.of(
                    FactExtractor.Fact.single(
                        "priya", "employer", "Initech", "Priya works at Initech."));
            case "Priya moved to Acme last week." ->
                List.of(
                    FactExtractor.Fact.single("priya", "employer", "Acme", "Priya works at Acme."));
            case "Tomas has a cat called Miso." ->
                List.of(
                    FactExtractor.Fact.single("tomas", "pet", "Miso", "Tomas has a cat, Miso."));
            default -> List.of();
          };
    }
  }

  @Autowired private MockMvc mvc;
  @Autowired private ObjectMapper json;

  private String remember(String user, Map<String, Object> fields) throws Exception {
    var body = new LinkedHashMap<String, Object>();
    body.put("memoryType", "semantic");
    body.put("authority", "HUMAN");
    body.put("userId", user);
    body.putAll(fields);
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

  private void consolidate(String user) throws Exception {
    mvc.perform(
            post("/api/v1/memories/consolidate")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("userId", user))))
        .andExpect(status().isOk());
  }

  private static final String FAR_FUTURE = "2100-01-01T00:00:00Z";

  /**
   * Every current summary of {@code type}: the segment's records valid far in the future, so every
   * closed reading is left out, with no query and so no retrieval in the way. Some summary holds
   * {@code holds}, and none carries {@code never}.
   */
  private void summaries(String user, String type, String holds, String never) throws Exception {
    var texts = "$.data[?(@.memoryType == '" + type + "')].text";
    mvc.perform(get("/api/v1/records").param("userId", user).param("validAt", FAR_FUTURE))
        .andExpect(status().isOk())
        .andExpect(jsonPath(texts, hasItem(containsString(holds))))
        .andExpect(jsonPath(texts, everyItem(not(containsString(never)))));
  }

  @Test
  void aStatedClaimAndItsCorrectionLeaveNoSummaryWithTheSupersededValue() throws Exception {
    var user = "jordan-owner";
    remember(
        user,
        Map.of(
            "text", "Jordan works at Initech.",
            "subject", "Jordan",
            "predicate", "employer",
            "object", "Initech"));
    remember(
        user,
        Map.of(
            "text", "Maria lives in Lisbon.",
            "subject", "Maria",
            "predicate", "residence",
            "object", "Lisbon"));
    // The first section has condensed the claim; now the correction arrives.
    remember(
        user,
        Map.of(
            "text", "Jordan works at Acme.",
            "subject", "Jordan",
            "predicate", "employer",
            "object", "Acme"));
    consolidate(user);

    summaries(user, "summary.section", "Jordan works at Acme.", "Initech");
    summaries(user, "summary.arc", "Jordan works at Acme.", "Initech");
    summaries(user, "summary.global", "Jordan works at Acme.", "Initech");
  }

  @Test
  void anExtractedFactAndItsCorrectionLeaveNoSummaryWithTheSupersededValue() throws Exception {
    var user = "priya-owner";
    remember(user, Map.of("text", "Priya joined Initech this spring."));
    remember(user, Map.of("text", "Tomas has a cat called Miso."));
    remember(user, Map.of("text", "Priya moved to Acme last week."));
    consolidate(user);

    summaries(user, "summary.section", "Priya works at Acme.", "Initech");
    summaries(user, "summary.global", "Priya works at Acme.", "Initech");
  }

  @Test
  void anUpdateReachesTheTierAndRetiresTheVersionItReplaced() throws Exception {
    var user = "office-owner";
    var old = remember(user, Map.of("text", "Jordan's office is on the third floor."));
    remember(user, Map.of("text", "The cafeteria opens at eight."));
    var body = new LinkedHashMap<String, Object>();
    body.put("memoryType", "semantic");
    body.put("authority", "HUMAN");
    body.put("userId", user);
    body.put("text", "Jordan's office moved to the fifth floor.");
    mvc.perform(
            put("/api/v1/memories/semantic/" + old)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(body)))
        .andExpect(status().isOk());
    consolidate(user);

    summaries(user, "summary.section", "fifth floor", "third floor");
    summaries(user, "summary.global", "fifth floor", "third floor");
    // One current global: the revision before the update was superseded, not left beside it.
    mvc.perform(get("/api/v1/records").param("userId", user).param("validAt", FAR_FUTURE))
        .andExpect(jsonPath("$.data[?(@.memoryType == 'summary.global')]", hasSize(1)));
  }
}
