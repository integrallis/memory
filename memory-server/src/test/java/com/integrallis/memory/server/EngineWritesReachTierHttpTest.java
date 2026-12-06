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
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.RequestBuilder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * #561 over HTTP: with consolidation on, what the engine admits on its own paths reaches the
 * consolidation tiers, not only what {@code POST /api/v1/memories} writes. Episodes a session
 * promotion admits are condensed into a section, and so is the summary a compaction pass writes;
 * forgetting a promoted turn, folded or not, re-derives the sections that carried its text (#553).
 * The derived-source policy is {@code flag}, as in {@code ForgetFoldedTurnHttpTest}; the forget of
 * a turn that was never folded runs under {@code retire-exclusive} ({@link RetireExclusive}).
 *
 * <p>The summariser is a toy that joins its inputs, so a section's text is exactly what reached the
 * tier. The section size is two and the arc size is out of reach, so every pair of sources the tier
 * is offered becomes one section and nothing else is derived.
 */
@SpringBootTest(
    properties = {
      "memory.server.consolidation.enabled=true",
      "memory.server.consolidation.section-size=2",
      "memory.server.consolidation.arc-size=50",
      "memory.server.facts.enabled=false",
      "memory.server.derived.on-source-retired=flag"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(EngineWritesReachTierHttpTest.Toys.class)
class EngineWritesReachTierHttpTest {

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
      return (texts, instruction) -> {
        var tracked = TRACKED;
        var memory = MEMORY.get();
        if (tracked != null && memory != null) {
          EPISODES_AT_SUMMARY.add(
              memory.engine().records(tracked).stream()
                  .filter(r -> r.typeId().equals("episodic"))
                  .count());
        }
        return "SUMMARY<" + String.join(" | ", texts) + ">";
      };
    }
  }

  /** The engine, read by the toy summariser to see what was stored when it was called. */
  static final java.util.concurrent.atomic.AtomicReference<com.integrallis.memory.facade.Memory>
      MEMORY = new java.util.concurrent.atomic.AtomicReference<>();

  /** The segment whose stored episodes the summariser counts at each call, or null. */
  static volatile com.integrallis.memory.api.model.MemoryScope TRACKED;

  /** How many episodes the tracked segment held at each summariser call. */
  static final List<Long> EPISODES_AT_SUMMARY = new java.util.concurrent.CopyOnWriteArrayList<>();

  @Autowired MockMvc mvc;

  @Autowired
  void engine(com.integrallis.memory.facade.Memory memory) {
    MEMORY.set(memory);
  }

  private final ObjectMapper json = new ObjectMapper();

  private JsonNode data(RequestBuilder request) throws Exception {
    var body = mvc.perform(request).andReturn().getResponse().getContentAsString();
    return json.readTree(body).path("data");
  }

  private void append(String user, String content) throws Exception {
    mvc.perform(
            post("/api/v1/sessions/s1/messages")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Map.of("userId", user, "role", "user", "content", content))))
        .andExpect(status().isCreated());
  }

  private void promote(String user) throws Exception {
    mvc.perform(post("/api/v1/sessions/s1/promote").param("userId", user))
        .andExpect(status().isOk());
  }

  private List<String> turns(String user) throws Exception {
    var out = new ArrayList<String>();
    data(get("/api/v1/sessions/s1").param("userId", user))
        .path("messages")
        .forEach(m -> out.add(m.path("id").asString()));
    return out;
  }

  /** The current {@code summary.section} records of the user's segment. */
  private List<JsonNode> currentSectionRecords(String user) throws Exception {
    var now = Instant.now().toString();
    var out = new ArrayList<JsonNode>();
    data(get("/api/v1/records").param("userId", user).param("validAt", now).param("knownAt", now))
        .forEach(
            r -> {
              if ("summary.section".equals(r.path("memoryType").asString())) {
                out.add(r);
              }
            });
    return out;
  }

  /** The texts of the current {@code summary.section} records of the user's segment. */
  private List<String> currentSections(String user) throws Exception {
    return currentSectionRecords(user).stream().map(r -> r.path("text").asString()).toList();
  }

  /** The ids of the user's current records of {@code type}. */
  private List<String> currentIds(String user, String type) throws Exception {
    var now = Instant.now().toString();
    var out = new ArrayList<String>();
    data(get("/api/v1/records").param("userId", user).param("validAt", now).param("knownAt", now))
        .forEach(
            r -> {
              if (type.equals(r.path("memoryType").asString())) {
                out.add(r.path("id").asString());
              }
            });
    return out;
  }

  /** How many times {@code text} occurs across the current sections' texts. */
  private int occurrences(String user, String text) throws Exception {
    var count = 0;
    for (var section : currentSections(user)) {
      for (var at = section.indexOf(text); at >= 0; at = section.indexOf(text, at + 1)) {
        count++;
      }
    }
    return count;
  }

  private void rememberEpisode(String user, String text) throws Exception {
    mvc.perform(
            post("/api/v1/memories")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Map.of(
                            "userId",
                            user,
                            "memoryType",
                            "episodic",
                            "authority",
                            "HUMAN",
                            "text",
                            text))))
        .andExpect(status().isCreated());
  }

  /** Maintenance folds every episode of the user; answers how many summaries it wrote. */
  private int fold(String user, int minimumToFold) throws Exception {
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
                        Integer.toString(minimumToFold)))))
        .path("consolidation")
        .path("summaries")
        .asInt();
  }

  /**
   * The tier runs after the promotion, not between its admissions: the promotion holds its
   * session's lock across them, and a tier may call the summarizer. Run in between, the summariser
   * is called when the second episode completes a section, before the third is stored; run after,
   * all three are stored by then. Either way a section holds at most the section size (review of
   * #565): two of the three are a section and the third is pending.
   */
  @Test
  void aPromotionsTierWorkRunsAfterAllItsAdmissions() throws Exception {
    var user = "quill-after";
    append(user, "I moved to Lisbon last spring.");
    append(user, "I bought a red bike for commuting.");
    append(user, "I play chess on Fridays.");
    EPISODES_AT_SUMMARY.clear();
    TRACKED = com.integrallis.memory.api.model.MemoryScope.of("default", user);
    try {
      promote(user);
    } finally {
      TRACKED = null;
    }

    assertThat(EPISODES_AT_SUMMARY).as("episodes stored at each summariser call").containsOnly(3L);
    assertThat(currentSectionRecords(user))
        .singleElement()
        .satisfies(
            section ->
                assertThat(section.path("metadata").path("derivedFrom").asString().split(","))
                    .hasSize(2));
  }

  /**
   * A compaction summary reaches the tier, and the episodes it folds leave it (review of #565): the
   * section that condensed two of them is retired, the pending third is dropped, and the summary is
   * condensed in their place. Nothing the summary restates is condensed twice.
   */
  @Test
  void aCompactionSummaryReachesTheTierAndNoSourceIsCondensedTwice() throws Exception {
    var user = "quill-compacted";
    rememberEpisode(user, "I moved to Lisbon last spring.");
    rememberEpisode(user, "I bought a red bike for commuting.");
    rememberEpisode(user, "I play chess on Fridays.");
    // Written through REST: the first two are a section, the third is pending.
    assertThat(currentSections(user)).hasSize(1);

    assertThat(fold(user, 3)).isEqualTo(1);
    rememberEpisode(user, "I drink green tea in the morning.");

    assertThat(currentSections(user))
        .as("the summary and the next episode make the one current section")
        .singleElement()
        .satisfies(section -> assertThat(section).contains("SUMMARY<", "green tea"));
    for (var text : List.of("Lisbon", "red bike", "chess")) {
      assertThat(occurrences(user, text)).as("current sections carrying %s", text).isEqualTo(1);
    }
  }

  /**
   * A claim trunk is a derivation over claims the tier already condenses (review of #565): it is
   * not offered to the tier, so the claims are not condensed a second time through it.
   */
  @Test
  void aTrunkDoesNotReachTheTier() throws Exception {
    var user = "quill-trunks";
    for (var claim :
        List.of(
            List.of("Igor of Kiev married Olga of Kiev.", "igor-of-kiev", "spouse", "Olga of Kiev"),
            List.of("Olga of Kiev died in Rodez.", "olga-of-kiev", "death-place", "Rodez"))) {
      mvc.perform(
              post("/api/v1/memories")
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(
                      json.writeValueAsString(
                          Map.of(
                              "userId",
                              user,
                              "memoryType",
                              "semantic",
                              "authority",
                              "HUMAN",
                              "text",
                              claim.get(0),
                              "subject",
                              claim.get(1),
                              "predicate",
                              claim.get(2),
                              "object",
                              claim.get(3)))))
          .andExpect(status().isCreated());
    }
    assertThat(currentSections(user)).hasSize(1);

    mvc.perform(
            post("/api/v1/memories/trunks")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("userId", user))))
        .andExpect(status().isOk());
    var trunks = currentIds(user, "trunk");
    assertThat(trunks).as("trunks written").isNotEmpty();

    assertThat(currentSectionRecords(user))
        .as("no section condenses a trunk")
        .singleElement()
        .satisfies(
            section ->
                assertThat(section.path("metadata").path("derivedFrom").asString().split(","))
                    .doesNotContainAnyElementsOf(trunks));
  }

  @Test
  void forgettingAFoldedTurnRederivesTheSectionsOverTheFold() throws Exception {
    var user = "quill-folded";
    append(user, "I moved to Lisbon last spring.");
    append(user, "I bought a red bike for commuting.");
    append(user, "I play chess on Fridays.");
    promote(user);
    var turns = turns(user);
    assertThat(currentSections(user))
        .as("the promoted episodes reached the tier")
        .anyMatch(text -> text.contains("Lisbon"));
    assertThat(fold(user, 3)).isEqualTo(1);

    mvc.perform(delete("/api/v1/sessions/s1/messages/" + turns.get(0)).param("userId", user))
        .andExpect(status().isOk());

    assertThat(currentSections(user))
        .as("the un-fold re-derives every section that carried the turn")
        .noneMatch(text -> text.contains("Lisbon"))
        .anyMatch(text -> text.contains("red bike") && text.contains("chess"));
  }

  /**
   * Under {@code retire-exclusive}, forgetting a turn retires the episode promoted from it alone,
   * which the tier then re-derives its section without. (Under {@code flag}, the class's policy,
   * the episode is only marked and stays current, so the section rightly keeps it.)
   */
  @Nested
  @TestPropertySource(properties = "memory.server.derived.on-source-retired=retire-exclusive")
  class RetireExclusive {

    @Test
    void aPromotedEpisodeReachesASectionAndForgettingItsTurnRederivesIt() throws Exception {
      var user = "quill-promoted";
      append(user, "I moved to Lisbon last spring.");
      append(user, "I bought a red bike for commuting.");
      promote(user);

      assertThat(currentSections(user))
          .as("the two promoted episodes complete a section")
          .anyMatch(text -> text.contains("Lisbon") && text.contains("red bike"));

      mvc.perform(
              delete("/api/v1/sessions/s1/messages/" + turns(user).get(0)).param("userId", user))
          .andExpect(status().isOk());

      assertThat(currentSections(user))
          .as("the forgotten turn's text is in no current section")
          .noneMatch(text -> text.contains("Lisbon"));
    }
  }
}
