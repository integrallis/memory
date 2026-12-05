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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.Summarizer;
import com.integrallis.memory.core.Compaction;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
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
import org.springframework.test.web.servlet.RequestBuilder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * #530 over HTTP, under {@code memory.server.derived.on-source-retired=flag}: three session turns
 * are promoted and maintenance folds them into one compaction summary. {@code DELETE
 * /api/v1/sessions/{id}/messages/{turnId}} on the first turn retires the summary and answers the
 * two episodes it reinstated; neither search nor the current records serve the forgotten turn's
 * text afterwards, and the other two turns are found by search. The summariser is a toy that joins
 * its inputs, so the summary's text is exactly what it folded.
 */
@SpringBootTest(
    properties = {
      "memory.server.facts.enabled=false",
      "memory.server.derived.on-source-retired=flag"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(ForgetFoldedTurnHttpTest.Toys.class)
class ForgetFoldedTurnHttpTest {

  @TestConfiguration
  static class Toys {
    /** Bag of words, so a query shares a direction with every text holding its words. */
    @Bean
    com.integrallis.memory.api.inference.Embedder embedder() {
      return new com.integrallis.memory.api.inference.Embedder() {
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
      return (texts, instruction) -> "SUMMARY<" + String.join(" | ", texts) + ">";
    }
  }

  private static final String USER = "quill-unfold";

  @Autowired MockMvc mvc;
  private final ObjectMapper json = new ObjectMapper();

  private JsonNode data(RequestBuilder request) throws Exception {
    var body = mvc.perform(request).andReturn().getResponse().getContentAsString();
    return json.readTree(body).path("data");
  }

  private void append(String content) throws Exception {
    mvc.perform(
            post("/api/v1/sessions/s1/messages")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Map.of("userId", USER, "role", "user", "content", content))))
        .andExpect(status().isCreated());
  }

  private List<JsonNode> currentRecords() throws Exception {
    var now = Instant.now().toString();
    var out = new ArrayList<JsonNode>();
    data(get("/api/v1/records").param("userId", USER).param("validAt", now).param("knownAt", now))
        .forEach(out::add);
    return out;
  }

  private List<String> searched(String query) throws Exception {
    var out = new ArrayList<String>();
    data(post("/api/v1/memories/search")
            .contentType(MediaType.APPLICATION_JSON)
            .content(json.writeValueAsString(Map.of("userId", USER, "query", query, "limit", 20))))
        .forEach(hit -> out.add(hit.toString()));
    return out;
  }

  @Test
  void forgettingAFoldedTurnUnfoldsTheSummaryOverHttp() throws Exception {
    append("I moved to Lisbon last spring.");
    append("I bought a red bike for commuting.");
    append("I play chess on Fridays.");
    mvc.perform(post("/api/v1/sessions/s1/promote").param("userId", USER))
        .andExpect(status().isOk());
    var lisbonTurn =
        data(get("/api/v1/sessions/s1").param("userId", USER))
            .path("messages")
            .path(0)
            .path("id")
            .asString();
    Thread.sleep(5);
    var folded =
        data(
            post("/api/v1/memories/maintenance")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Map.of(
                            "userId",
                            USER,
                            "deduplicate",
                            "false",
                            "consolidateType",
                            "episodic",
                            "olderThanDays",
                            "0",
                            "minimumToFold",
                            "3"))));
    assertThat(folded.path("consolidation").path("summaries").asInt())
        .as("%s", folded)
        .isEqualTo(1);
    var summary =
        currentRecords().stream()
            .filter(r -> r.path("metadata").has(Compaction.SUMMARY_KEY))
            .findFirst()
            .orElseThrow();
    assertThat(summary.path("text").asString()).contains("Lisbon");

    var forgotten =
        data(delete("/api/v1/sessions/s1/messages/" + lisbonTurn).param("userId", USER));

    assertThat(forgotten.path("retired").toString()).contains(summary.path("id").asString());
    assertThat(forgotten.path("reinstated").size()).isEqualTo(2);
    assertThat(currentRecords())
        .extracting(r -> r.path("text").asString())
        .noneMatch(c -> c.contains("Lisbon"))
        .anyMatch(c -> c.contains("red bike"))
        .anyMatch(c -> c.contains("chess"));
    assertThat(searched("Where did Quill move? Lisbon last spring"))
        .noneMatch(c -> c.contains("Lisbon"));
    assertThat(searched("red bike for commuting")).anyMatch(c -> c.contains("red bike"));
  }

  // ---------- #554 follow-ups over HTTP ----------

  private void appendAs(String user, String session, String content) throws Exception {
    mvc.perform(
            post("/api/v1/sessions/" + session + "/messages")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Map.of("userId", user, "role", "user", "content", content))))
        .andExpect(status().isCreated());
  }

  private List<JsonNode> currentRecordsOf(String user) throws Exception {
    var now = Instant.now().toString();
    var out = new ArrayList<JsonNode>();
    data(get("/api/v1/records").param("userId", user).param("validAt", now).param("knownAt", now))
        .forEach(out::add);
    return out;
  }

  /** Maintenance folds every episode of {@code user}; answers the summaries it wrote. */
  private int fold(String user) throws Exception {
    Thread.sleep(5);
    return data(post("/api/v1/memories/maintenance")
            .contentType(MediaType.APPLICATION_JSON)
            .content(
                json.writeValueAsString(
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
                        "2"))))
        .path("consolidation")
        .path("summaries")
        .asInt();
  }

  /** Three turns promoted and folded into one summary; answers the session's turn ids. */
  private List<String> threeTurnsFolded(String user) throws Exception {
    appendAs(user, "s1", "I moved to Lisbon last spring.");
    appendAs(user, "s1", "I bought a red bike for commuting.");
    appendAs(user, "s1", "I play chess on Fridays.");
    mvc.perform(post("/api/v1/sessions/s1/promote").param("userId", user))
        .andExpect(status().isOk());
    var turns = new ArrayList<String>();
    data(get("/api/v1/sessions/s1").param("userId", user))
        .path("messages")
        .forEach(m -> turns.add(m.path("id").asString()));
    assertThat(fold(user)).isEqualTo(1);
    return turns;
  }

  private JsonNode currentSummaryOf(String user) throws Exception {
    return currentRecordsOf(user).stream()
        .filter(r -> r.path("metadata").has(Compaction.SUMMARY_KEY))
        .findFirst()
        .orElseThrow();
  }

  /** #554 item 2: the user edits the compaction summary, then forgets a folded turn. */
  @Test
  void anEditedSummaryIsUnfoldedOverHttp() throws Exception {
    var user = "quill-edited";
    var turns = threeTurnsFolded(user);
    var summary = currentSummaryOf(user);
    var editResponse =
        mvc.perform(
                org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put(
                        "/api/v1/memories/"
                            + summary.path("memoryType").asString()
                            + "/"
                            + summary.path("id").asString())
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(
                        json.writeValueAsString(
                            Map.of(
                                "userId",
                                user,
                                "memoryType",
                                summary.path("memoryType").asString(),
                                "authority",
                                "HUMAN",
                                "text",
                                summary.path("text").asString() + " (edited)"))))
            .andReturn()
            .getResponse();
    var editBody = editResponse.getContentAsString();
    assertThat(editResponse.getStatus()).as("%s %s", summary, editBody).isEqualTo(200);
    var editedId = json.readTree(editBody).path("data").path("id").asString();
    assertThat(editedId).isNotBlank().isNotEqualTo(summary.path("id").asString());

    var forgotten =
        data(delete("/api/v1/sessions/s1/messages/" + turns.get(0)).param("userId", user));

    assertThat(forgotten.path("retired").toString()).as("%s", forgotten).contains(editedId);
    assertThat(forgotten.path("reinstated").size()).isEqualTo(2);
    assertThat(currentRecordsOf(user))
        .extracting(r -> r.path("text").asString())
        .noneMatch(c -> c.contains("Lisbon"))
        .anyMatch(c -> c.contains("red bike"))
        .anyMatch(c -> c.contains("chess"));
  }

  /**
   * #554 item 5: forgetting a turn of a summary that refolded reinstated episodes answers ids
   * minted afresh, not ids that grow by a summary id per un-fold.
   */
  @Test
  void reinstatedIdsDoNotChainSummaryIdsOverHttp() throws Exception {
    var user = "quill-ids";
    var turns = threeTurnsFolded(user);
    var first = data(delete("/api/v1/sessions/s1/messages/" + turns.get(0)).param("userId", user));
    var firstSummary = first.path("retired").path(0).asString();
    assertThat(fold(user)).isEqualTo(1);

    var second = data(delete("/api/v1/sessions/s1/messages/" + turns.get(1)).param("userId", user));

    assertThat(second.path("reinstated").size()).as("%s", second).isEqualTo(1);
    for (var answer : List.of(first, second)) {
      for (var id : answer.path("reinstated")) {
        assertThat(id.asString()).doesNotContain("~").hasSizeLessThanOrEqualTo(64);
      }
    }
    assertThat(second.toString()).doesNotContain("~" + firstSummary);
  }

  /** #554 item 6: /config describes the cascade of the policy in force, here flag. */
  @Test
  void configDescribesTheCascadeOfThePolicyInForce() throws Exception {
    var config = data(get("/api/v1/config"));

    assertThat(config.path("derivedCascade").asString())
        .startsWith("policy=flag")
        .contains("turnForgotten=unfolds-compaction-summary");
  }
}
