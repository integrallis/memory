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
      return (texts, instruction) -> "SUMMARY<" + String.join(" | ", texts) + ">";
    }
  }

  @Autowired MockMvc mvc;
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

  /** The texts of the current {@code summary.section} records of the user's segment. */
  private List<String> currentSections(String user) throws Exception {
    var now = Instant.now().toString();
    var out = new ArrayList<String>();
    data(get("/api/v1/records").param("userId", user).param("validAt", now).param("knownAt", now))
        .forEach(
            r -> {
              if ("summary.section".equals(r.path("memoryType").asString())) {
                out.add(r.path("text").asString());
              }
            });
    return out;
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
   * session's lock across them, and a tier may call the summarizer. Run in between, the second
   * episode would complete a section of two before the third was admitted; run after, the tier is
   * built over all three, which make one section.
   */
  @Test
  void aPromotionsTierWorkRunsAfterAllItsAdmissions() throws Exception {
    var user = "quill-after";
    append(user, "I moved to Lisbon last spring.");
    append(user, "I bought a red bike for commuting.");
    append(user, "I play chess on Fridays.");
    promote(user);

    assertThat(currentSections(user))
        .singleElement()
        .satisfies(section -> assertThat(section).contains("Lisbon", "red bike", "chess"));
  }

  @Test
  void aCompactionSummaryReachesASection() throws Exception {
    var user = "quill-compacted";
    for (var text :
        List.of(
            "I moved to Lisbon last spring.",
            "I bought a red bike for commuting.",
            "I play chess on Fridays.")) {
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
    // Written through REST: the first two are a section, the third is pending.
    assertThat(currentSections(user)).hasSize(1);

    assertThat(fold(user, 3)).isEqualTo(1);

    assertThat(currentSections(user))
        .as("the compaction summary completes the next section with the pending episode")
        .anyMatch(text -> text.contains("SUMMARY<SUMMARY<") || text.contains("| SUMMARY<"));
  }

  @Test
  void forgettingAFoldedTurnRederivesTheSectionsOverTheFold() throws Exception {
    var user = "quill-folded";
    append(user, "I moved to Lisbon last spring.");
    append(user, "I bought a red bike for commuting.");
    append(user, "I play chess on Fridays.");
    promote(user);
    var turns = turns(user);
    assertThat(fold(user, 3)).isEqualTo(1);
    assertThat(currentSections(user))
        .as("the promoted episodes and the summary that folded them reached the tier")
        .anyMatch(text -> text.contains("Lisbon"))
        .anyMatch(text -> text.contains("chess"));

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
