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
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * #574 over HTTP: with agent memories private, a user-level maintenance fold ({@code POST
 * /api/v1/memories/maintenance} with {@code consolidateType}) folds per owner. Alpha's promoted
 * episodes fold into a summary alpha owns, beta's into one beta owns, and the user's own episodes
 * (no agent) into a summary no agent owns; each summary carries the scope and access of what it
 * folded. Each agent still recalls a summary of its own episodes, no summary mixes owners, and a
 * third agent reads neither agent's summary.
 *
 * <p>Consolidation tiers are on (sections of two), as in the review of #565, so the fold also goes
 * through {@code Consolidation.onFolded} and the governor feed. The summariser is a toy that joins
 * its inputs, so a summary's text is exactly what it folded.
 */
@SpringBootTest(
    properties = {
      "memory.server.facts.enabled=false",
      "memory.server.derived.on-source-retired=flag",
      "memory.server.consolidation.enabled=true",
      "memory.server.consolidation.section-size=2",
      "memory.server.consolidation.arc-size=50",
      "memory.server.isolation.agent-private=true"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(CompactionFoldsPerAgentHttpTest.Toys.class)
class CompactionFoldsPerAgentHttpTest {

  @TestConfiguration
  static class Toys {
    /** Bag of words hashed onto 64 axes, so a query shares axes with the texts it names. */
    @Bean
    com.integrallis.memory.api.inference.Embedder embedder() {
      return new com.integrallis.memory.api.inference.Embedder() {
        @Override
        public float[] embed(String text) {
          var v = new float[64];
          for (var w : text.toLowerCase(java.util.Locale.ROOT).split("[^a-z0-9]+")) {
            if (!w.isEmpty()) {
              v[Math.floorMod(w.hashCode(), 64)] += 1;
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

  private static final List<String> ALPHA =
      List.of(
          "Alpha secret: the launch code is 1234.",
          "Alpha secret: the vault is in Oslo.",
          "Alpha secret: the boss is leaving.");
  private static final List<String> BETA =
      List.of(
          "Beta note: lunch is at noon.",
          "Beta note: the printer is broken.",
          "Beta note: the meeting moved.");
  private static final List<String> USER =
      List.of("User note: buy milk.", "User note: call mom.", "User note: water the plants.");

  /** A promoted turn's episode text: the turn's role, then its content. */
  private static List<String> promoted(List<String> turns) {
    return turns.stream().map(turn -> "user: " + turn).toList();
  }

  @Autowired MockMvc mvc;
  private final ObjectMapper json = new ObjectMapper();

  private void append(String session, String user, String agent, String content) throws Exception {
    var body =
        new HashMap<String, Object>(Map.of("userId", user, "role", "user", "content", content));
    if (agent != null) {
      body.put("agentId", agent);
    }
    mvc.perform(
            post("/api/v1/sessions/" + session + "/messages")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(body)))
        .andExpect(status().isCreated());
  }

  private void promote(String session, String user, String agent) throws Exception {
    var request = post("/api/v1/sessions/" + session + "/promote").param("userId", user);
    if (agent != null) {
      request = request.param("agentId", agent);
    }
    mvc.perform(request).andExpect(status().isOk());
  }

  private void tell(String session, String user, String agent, List<String> texts)
      throws Exception {
    for (var text : texts) {
      append(session, user, agent, text);
    }
    promote(session, user, agent);
  }

  private JsonNode fold(String user) throws Exception {
    Thread.sleep(5); // olderThanDays=0 folds what was recorded before the pass's instant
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
                    .content(json.writeValueAsString(body)))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
    return json.readTree(response).path("data").path("consolidation");
  }

  /** The records current now in {@code agent}'s view (the user's own when null). */
  private List<JsonNode> view(String user, String agent) throws Exception {
    var now = Instant.now().toString();
    var request =
        get("/api/v1/records").param("userId", user).param("validAt", now).param("knownAt", now);
    if (agent != null) {
      request = request.param("agentId", agent);
    }
    var body =
        mvc.perform(request)
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
    var out = new ArrayList<JsonNode>();
    json.readTree(body).path("data").forEach(out::add);
    return out;
  }

  private static List<JsonNode> compactionSummaries(List<JsonNode> records) {
    return records.stream().filter(r -> r.path("metadata").has(Compaction.SUMMARY_KEY)).toList();
  }

  private static String agentOf(JsonNode record) {
    var agent = record.path("agentId");
    return agent.isMissingNode() || agent.isNull() ? "" : agent.asString();
  }

  private List<String> search(String user, String agent, String query) throws Exception {
    var body = new HashMap<String, Object>(Map.of("query", query, "userId", user, "limit", 10));
    body.put("agentId", agent);
    var response =
        mvc.perform(
                post("/api/v1/memories/search")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsString(body)))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
    var texts = new ArrayList<String>();
    json.readTree(response).path("data").forEach(hit -> texts.add(hit.path("text").asString()));
    return texts;
  }

  @Test
  void aUserLevelFoldWritesOneSummaryPerOwnerAndNoneMixesOwners() throws Exception {
    tell("sa", "fx", "alpha", ALPHA);
    tell("sb", "fx", "beta", BETA);
    tell("sc", "fx", null, USER);

    var report = fold("fx");
    assertThat(report.path("folded").asInt()).as("report: %s", report).isEqualTo(9);
    assertThat(report.path("summaries").asInt())
        .as("one summary per owner (alpha, beta, no agent): %s", report)
        .isEqualTo(3);

    // Each agent's own view holds exactly one compaction summary: its own, folding only its own
    // episodes.
    for (var owner : List.of(Map.entry("alpha", ALPHA), Map.entry("beta", BETA))) {
      var agent = owner.getKey();
      var own =
          compactionSummaries(view("fx", agent)).stream()
              .filter(r -> agent.equals(agentOf(r)))
              .toList();
      assertThat(own).as("%s's own compaction summaries", agent).hasSize(1);
      var text = own.getFirst().path("text").asString();
      for (var episode : owner.getValue()) {
        assertThat(text).as("%s's summary", agent).contains("user: " + episode);
      }
    }

    // No summary anywhere mixes owners: each names only its owner's episodes.
    // The user's own view reads every owner's (only an agent principal is held to its own), so the
    // views overlap; collected by id.
    var all = new java.util.LinkedHashMap<String, JsonNode>();
    for (var agent : new String[] {"alpha", "beta", null}) {
      compactionSummaries(view("fx", agent)).forEach(r -> all.put(r.path("id").asString(), r));
    }
    assertThat(all).hasSize(3);
    assertThat(all.values())
        .extracting(CompactionFoldsPerAgentHttpTest::agentOf)
        .containsExactlyInAnyOrder("alpha", "beta", "");
    for (var summary : all.values()) {
      var text = summary.path("text").asString();
      var expected =
          switch (agentOf(summary)) {
            case "alpha" -> ALPHA;
            case "beta" -> BETA;
            case "" -> USER;
            default -> throw new AssertionError("unexpected owner: " + summary);
          };
      assertThat(text)
          .as("summary owned by '%s'", agentOf(summary))
          .startsWith("SUMMARY<")
          .endsWith(">");
      // A promotion admits its turns at one instant, so the fold orders them by text; compared as
      // a set.
      assertThat(text.substring("SUMMARY<".length(), text.length() - 1).split(" \\| "))
          .as("summary owned by '%s'", agentOf(summary))
          .containsExactlyInAnyOrderElementsOf(promoted(expected));
    }

    // Each agent still recalls its own episodes, through its summary.
    assertThat(search("fx", "alpha", "launch code"))
        .anySatisfy(t -> assertThat(t).contains("launch code is 1234"))
        .noneSatisfy(t -> assertThat(t).contains("Beta note"));
    assertThat(search("fx", "beta", "printer broken"))
        .anySatisfy(t -> assertThat(t).contains("the printer is broken"))
        .noneSatisfy(t -> assertThat(t).contains("Alpha secret"));

    // A third agent reads neither agent's episodes nor their summaries; the user's summary, which
    // no agent owns, it may read.
    var gamma = view("fx", "gamma");
    assertThat(gamma)
        .extracting(r -> r.path("text").asString())
        .noneSatisfy(t -> assertThat(t).contains("Alpha secret"))
        .noneSatisfy(t -> assertThat(t).contains("Beta note"));
    assertThat(compactionSummaries(gamma)).allSatisfy(r -> assertThat(agentOf(r)).isEmpty());
    assertThat(search("fx", "gamma", "launch code printer"))
        .noneSatisfy(t -> assertThat(t).contains("Alpha secret"))
        .noneSatisfy(t -> assertThat(t).contains("Beta note"));
  }

  @Test
  void anAgentWithFewerThanTheMinimumKeepsItsEpisodesUnfolded() throws Exception {
    tell("ta", "fy", "alpha", ALPHA.subList(0, 2));
    tell("tb", "fy", "beta", BETA);

    var report = fold("fy");
    assertThat(report.path("summaries").asInt()).as("report: %s", report).isEqualTo(1);
    assertThat(report.path("folded").asInt()).as("report: %s", report).isEqualTo(3);

    // Alpha's two episodes are not folded into beta's summary, nor into one of their own: they
    // stay current in alpha's view as themselves.
    var alpha = view("fy", "alpha");
    assertThat(compactionSummaries(alpha))
        .noneSatisfy(r -> assertThat(agentOf(r)).isEqualTo("alpha"));
    assertThat(alpha)
        .extracting(r -> r.path("text").asString())
        .containsAll(promoted(ALPHA.subList(0, 2)));
  }
}
