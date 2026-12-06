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
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.Embedder;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.builder.SpringApplicationBuilder;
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
 * Packed recall context (#73) reached through the server: {@code memory.server.context.packing} and
 * {@code memory.server.context.budget-tokens} decide what {@code POST /api/v1/memories/context}
 * answers, and {@code /api/v1/config} reports both. The ceiling is the library's ({@code
 * ContextAssembler}); the server only configures it.
 *
 * <p>Three memories, each a title line and a long body. At a 160-token budget greedy fill fits one
 * whole memory beside the header; the index fits all three titles. With no budget, everything is
 * injected whole.
 */
class ContextPackingHttpTest {

  static final String USER = "packer";
  static final String QUERY = "What should I remember?";

  static final List<String> TITLES =
      List.of(
          "Release checklist for the payments service",
          "Jordan's travel preferences",
          "Office wifi password rotation");

  static final List<String> BODIES =
      List.of(
          TITLES.get(0)
              + "\nStep one: freeze the branch and announce the freeze in the release channel."
              + " Step two: run the migration dry run against the staging copy and attach its log."
              + " Step three: page the on-call engineer before the deploy window opens, and keep"
              + " the rollback script open in a second terminal until the canary is healthy.",
          TITLES.get(1)
              + "\nAisle seat, never a red-eye flight, trains for any trip under four hours, and"
              + " refundable fares whenever the trip is for work. Hotels within walking distance"
              + " of the office, a gym if possible, and no shared rooms at offsites under any"
              + " circumstances. Expenses are filed within a week of returning home.",
          TITLES.get(2)
              + "\nThe guest network password rotates on the first Monday of each month and is"
              + " posted on the kitchen whiteboard by facilities. Staff use certificates, not"
              + " the guest password; a laptop that cannot join should be taken to the IT desk on"
              + " the third floor rather than connected to the guest network instead.");

  @TestConfiguration
  static class Fixture {
    @Bean
    Embedder embedder() {
      return new Embedder() {
        @Override
        public float[] embed(String text) {
          // Each memory on its own axis, the question between them: recall returns all three.
          var i = BODIES.indexOf(text);
          if (i >= 0) {
            var vector = new float[4];
            vector[i] = 1;
            return vector;
          }
          return new float[] {0.577f, 0.577f, 0.577f, 0};
        }

        @Override
        public int dimension() {
          return 4;
        }
      };
    }
  }

  static void seed(MockMvc mvc, ObjectMapper json) throws Exception {
    for (var body : BODIES) {
      mvc.perform(
              post("/api/v1/memories")
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(
                      json.writeValueAsString(
                          Authored.body(
                              Map.of("text", body, "memoryType", "semantic", "userId", USER)))))
          .andExpect(status().isCreated());
    }
  }

  static JsonNode context(MockMvc mvc, ObjectMapper json) throws Exception {
    var body =
        mvc.perform(
                post("/api/v1/memories/context")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(
                        json.writeValueAsString(
                            Map.of("query", QUERY, "userId", USER, "limit", 5))))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
    return json.readTree(body).path("data");
  }

  static JsonNode config(MockMvc mvc, ObjectMapper json) throws Exception {
    var body = mvc.perform(get("/api/v1/config")).andReturn().getResponse().getContentAsString();
    return json.readTree(body).path("data");
  }

  static List<String> ids(JsonNode array) {
    var ids = new ArrayList<String>();
    array.forEach(id -> ids.add(id.asString()));
    return ids;
  }

  static long wholeBodies(String text) {
    return BODIES.stream().filter(text::contains).count();
  }

  /** The index strategy at a 160-token budget. */
  @Nested
  @SpringBootTest(
      properties = {
        "memory.server.index=brute",
        "memory.server.retrieval.recency=off",
        "memory.server.context.packing=index",
        "memory.server.context.budget-tokens=160"
      })
  @AutoConfigureMockMvc
  @ActiveProfiles("test")
  @Import(Fixture.class)
  class Index {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;

    @Test
    void configReportsTheStrategyAndTheBudget() throws Exception {
      var config = config(mvc, json);
      assertThat(config.path("contextPacking").asString()).isEqualTo("index");
      assertThat(config.path("contextBudgetTokens").asString()).isEqualTo("160");
    }

    @Test
    void theContextListsEveryMemoryByIdAndTitleAndEachOpensById() throws Exception {
      seed(mvc, json);
      var packed = context(mvc, json);

      assertThat(packed.path("strategy").asString()).isEqualTo("index");
      assertThat(packed.path("budgetTokens").asInt()).isEqualTo(160);
      assertThat(packed.path("tokensUsed").asInt()).isBetween(1, 160);
      assertThat(packed.path("truncated").asBoolean()).isFalse();
      var included = ids(packed.path("included"));
      assertThat(included).hasSize(3);
      var text = packed.path("text").asString();
      for (var id : included) {
        assertThat(text).contains("[" + id + "] (semantic) ");
      }
      assertThat(text).contains(TITLES.get(0), TITLES.get(1), TITLES.get(2));
      assertThat(wholeBodies(text)).as("no body is injected by the index").isZero();
      assertThat(text).doesNotContain("Step one");

      // Open on demand: the index's id reaches the full memory through the existing read route.
      var opened = new ArrayList<String>();
      for (var id : included) {
        var body =
            mvc.perform(get("/api/v1/memories/semantic/" + id).param("userId", USER))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString();
        opened.add(json.readTree(body).path("data").path("text").asString());
      }
      assertThat(opened).containsExactlyInAnyOrderElementsOf(BODIES);
    }
  }

  /** Greedy fill (the default strategy) under the same 160-token budget. */
  @Nested
  @SpringBootTest(
      properties = {
        "memory.server.index=brute",
        "memory.server.retrieval.recency=off",
        "memory.server.context.budget-tokens=160"
      })
  @AutoConfigureMockMvc
  @ActiveProfiles("test")
  @Import(Fixture.class)
  class GreedyWithBudget {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;

    @Test
    void theTailIsDroppedAndTheAnswerNamesIt() throws Exception {
      var config = config(mvc, json);
      assertThat(config.path("contextPacking").asString()).isEqualTo("greedy");
      assertThat(config.path("contextBudgetTokens").asString()).isEqualTo("160");

      seed(mvc, json);
      var packed = context(mvc, json);

      assertThat(packed.path("strategy").asString()).isEqualTo("greedy");
      assertThat(packed.path("tokensUsed").asInt()).isBetween(1, 160);
      assertThat(packed.path("truncated").asBoolean()).isTrue();
      assertThat(ids(packed.path("included"))).hasSize(1);
      assertThat(ids(packed.path("dropped"))).hasSize(2);
      var text = packed.path("text").asString();
      assertThat(wholeBodies(text)).isEqualTo(1);
      assertThat(text).contains("/160 tokens, 1 memories]");
    }
  }

  /** Nothing set: greedy, no ceiling, every recalled memory whole. */
  @Nested
  @SpringBootTest(properties = {"memory.server.index=brute", "memory.server.retrieval.recency=off"})
  @AutoConfigureMockMvc
  @ActiveProfiles("test")
  @Import(Fixture.class)
  class Defaults {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;

    @Test
    void everythingIsInjectedWholeAndConfigSaysNoCeiling() throws Exception {
      var config = config(mvc, json);
      assertThat(config.path("contextPacking").asString()).isEqualTo("greedy");
      assertThat(config.path("contextBudgetTokens").asString()).isEqualTo("0");

      seed(mvc, json);
      var packed = context(mvc, json);

      assertThat(packed.path("budgetTokens").asInt()).isZero();
      assertThat(packed.path("truncated").asBoolean()).isFalse();
      assertThat(ids(packed.path("dropped"))).isEmpty();
      var text = packed.path("text").asString();
      assertThat(wholeBodies(text)).isEqualTo(3);
      assertThat(text).doesNotContain("[context:");
    }
  }

  @Test
  void anUnknownStrategyOrANegativeBudgetStopsTheServer() {
    for (var setting :
        List.of(
            "--memory.server.context.packing=bogus", "--memory.server.context.budget-tokens=-1")) {
      assertThatThrownBy(
              () ->
                  new SpringApplicationBuilder(MemoryServerApplication.class, Fixture.class)
                      .profiles("test")
                      .run("--server.port=0", "--memory.server.index=brute", setting)
                      .close())
          .as(setting)
          .hasRootCauseInstanceOf(IllegalArgumentException.class)
          .rootCause()
          .hasMessageContaining("memory.server.context.");
    }
  }
}
