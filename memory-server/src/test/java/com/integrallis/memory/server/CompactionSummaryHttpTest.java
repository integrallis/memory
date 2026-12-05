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

import com.integrallis.memory.api.inference.Summarizer;
import com.integrallis.memory.core.Compaction;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * #508 over HTTP: {@code POST /api/v1/memories/maintenance} with {@code consolidateType} and a
 * summarizer folds a user's memories into a summary whose id is minted like every other write's
 * ({@code mem-<UUID>}), whose type is the folded type, and which carries the compaction-summary
 * marker. Two users folding the same type in one pass get different summary ids.
 */
@SpringBootTest(properties = {"memory.server.facts.enabled=false"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(CompactionSummaryHttpTest.Toys.class)
class CompactionSummaryHttpTest {

  @TestConfiguration
  static class Toys {
    /** Each text on one of eight axes. */
    @Bean
    com.integrallis.memory.api.inference.Embedder embedder() {
      return new com.integrallis.memory.api.inference.Embedder() {
        @Override
        public float[] embed(String text) {
          var v = new float[8];
          v[Math.floorMod(text.hashCode(), 8)] = 1;
          return v;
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

  @Autowired MockMvc mvc;
  private final ObjectMapper json = new ObjectMapper();

  private void remember(String user, String text) throws Exception {
    var body = new LinkedHashMap<String, Object>();
    body.put("userId", user);
    body.put("memoryType", "episodic");
    body.put("text", text);
    mvc.perform(
            post("/api/v1/memories")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Authored.body(body))))
        .andExpect(status().isCreated());
  }

  private JsonNode maintain(String user) throws Exception {
    var body =
        Map.of(
            "userId",
            user,
            "deduplicate",
            "false",
            "consolidateType",
            "episodic",
            "olderThanDays",
            "0",
            "minimumToFold",
            "3");
    var response =
        mvc.perform(
                post("/api/v1/memories/maintenance")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsString(Authored.body(body))))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
    return json.readTree(response).path("data").path("consolidation");
  }

  private ArrayList<JsonNode> summaries(String user) throws Exception {
    var body =
        mvc.perform(get("/api/v1/records").param("userId", user))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
    var out = new ArrayList<JsonNode>();
    for (var record : json.readTree(body).path("data")) {
      if (record.path("metadata").has(Compaction.SUMMARY_KEY)) {
        out.add(record);
      }
    }
    return out;
  }

  @Test
  void maintenanceFoldsIntoAMarkedSummaryWithAMintedId() throws Exception {
    for (var user : new String[] {"ida", "jon"}) {
      for (var i = 0; i < 3; i++) {
        remember(user, user + " attended standup on day " + i);
      }
    }
    Thread.sleep(5); // olderThanDays=0 folds what was recorded before the pass's instant

    var ida = maintain("ida");
    var jon = maintain("jon");
    assertThat(ida.path("folded").asInt()).as("ida's report: %s", ida).isEqualTo(3);
    assertThat(ida.path("summaries").asInt()).isEqualTo(1);
    assertThat(jon.path("summaries").asInt()).as("jon's report: %s", jon).isEqualTo(1);

    var idaSummaries = summaries("ida");
    var jonSummaries = summaries("jon");
    assertThat(idaSummaries).hasSize(1);
    assertThat(jonSummaries).hasSize(1);
    var summary = idaSummaries.getFirst();
    assertThat(summary.path("id").asString()).startsWith("mem-");
    assertThat(summary.path("memoryType").asString()).isEqualTo("episodic");
    assertThat(summary.path("metadata").path(Compaction.SUMMARY_KEY).asString())
        .isEqualTo("episodic");
    assertThat(summary.path("metadata").path("authority").asString()).isEqualTo("CONSOLIDATION");
    assertThat(summary.path("text").asString()).startsWith("SUMMARY<");
    assertThat(jonSummaries.getFirst().path("id").asString())
        .isNotEqualTo(summary.path("id").asString());
  }

  @Test
  void aCallersUpdateOfASummaryDoesNotCarryTheMarker() throws Exception {
    for (var i = 0; i < 3; i++) {
      remember("lee", "standup day " + i);
    }
    Thread.sleep(5);
    assertThat(maintain("lee").path("summaries").asInt()).isEqualTo(1);
    var summaryId = summaries("lee").getFirst().path("id").asString();

    var update = new LinkedHashMap<String, Object>();
    update.put("userId", "lee");
    update.put("memoryType", "episodic");
    update.put("text", "Caller-written text, not a summary.");
    mvc.perform(
            org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put(
                    "/api/v1/memories/episodic/" + summaryId)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Authored.body(update))))
        .andExpect(status().isOk());

    // The caller's version replaces the summary as the current record; it is the caller's text,
    // so it must not read as a compaction summary.
    assertThat(summaries("lee"))
        .extracting(r -> r.path("text").asString())
        .noneMatch(text -> text.startsWith("Caller-written"));
  }
}
