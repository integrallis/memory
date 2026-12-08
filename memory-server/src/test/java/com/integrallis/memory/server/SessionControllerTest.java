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
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThan;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.inference.Summarizer;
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
import tools.jackson.databind.ObjectMapper;

/**
 * Working memory over REST (W1.5, #10): turns append, the session reads back, and with
 * auto-compaction on an append that outgrows the budget promotes the consumed turns and folds them,
 * counted on /config. The budget here is 60 estimated tokens (240 characters) so six short turns
 * cross it.
 */
@SpringBootTest(
    properties = {
      "memory.server.facts.enabled=false",
      "memory.server.sessions.max-tokens=60",
      "memory.server.sessions.keep-recent=2",
      "memory.server.sessions.auto-compact=true"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
class SessionControllerTest {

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

    /** A summarizer that proves it ran: the fold count is in its output. */
    @Bean
    Summarizer summarizer() {
      return (texts, instruction) -> "SUMMARY of " + texts.get(0).lines().count() + " lines";
    }
  }

  @Autowired private MockMvc mvc;
  @Autowired private ObjectMapper json;

  private String append(String session, String role, String content) throws Exception {
    return mvc.perform(
            post("/api/v1/sessions/" + session + "/messages")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Map.of("userId", "jordan", "role", role, "content", content))))
        .andExpect(status().isCreated())
        .andReturn()
        .getResponse()
        .getContentAsString();
  }

  @Test
  void turnsAppendAndTheSessionReadsBackWithTheServersBudget() throws Exception {
    append("s-read", "user", "Where did we leave the budget review?");
    append("s-read", "assistant", "Thursday afternoon, after the travel freeze lifts.");
    mvc.perform(get("/api/v1/sessions/s-read").param("userId", "jordan"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.messages", hasSize(2)))
        .andExpect(jsonPath("$.data.messages[0].role", is("user")))
        .andExpect(jsonPath("$.data.messages[1].persisted", is(false)))
        .andExpect(jsonPath("$.data.maxTokens", is(60)))
        .andExpect(jsonPath("$.data.summary").doesNotExist());
    mvc.perform(get("/api/v1/sessions/nope").param("userId", "jordan"))
        .andExpect(status().isNotFound());
  }

  @Test
  void anAppendThatOutgrowsTheBudgetPromotesAndFoldsAndTheCountersSaySo() throws Exception {
    var before = config();
    String last = null;
    for (int i = 0; i < 6; i++) {
      last =
          append(
              "s-long",
              i % 2 == 0 ? "user" : "assistant",
              "Turn number " + i + " carries about fifty characters of conversation text.");
    }
    var tail = json.readTree(last).path("data");
    // the last append crossed the budget: turns were promoted, the consumed ones folded
    org.assertj.core.api.Assertions.assertThat(tail.path("promoted").asInt()).isGreaterThan(0);
    org.assertj.core.api.Assertions.assertThat(tail.path("compacted").asInt()).isGreaterThan(0);
    mvc.perform(get("/api/v1/sessions/s-long").param("userId", "jordan"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.summary", containsString("SUMMARY of")))
        .andExpect(jsonPath("$.data.messages", hasSize(lessThan(6))))
        .andExpect(jsonPath("$.data.messages", hasSize(greaterThan(1))));
    var after = config();
    org.assertj.core.api.Assertions.assertThat(Integer.parseInt(after.get("sessionCompactions")))
        .isGreaterThan(Integer.parseInt(before.get("sessionCompactions")));
    org.assertj.core.api.Assertions.assertThat(Integer.parseInt(after.get("sessionMessagesFolded")))
        .isGreaterThan(Integer.parseInt(before.get("sessionMessagesFolded")));
    org.assertj.core.api.Assertions.assertThat(
            Integer.parseInt(after.get("sessionRecordsPromoted")))
        .isGreaterThan(0);
    org.assertj.core.api.Assertions.assertThat(after.get("sessionAutoCompact")).isEqualTo("true");
    // what was promoted is now long-term memory, findable by search
    mvc.perform(
            post("/api/v1/memories/search")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Map.of("userId", "jordan", "query", "Turn number 0", "limit", 5))))
        .andExpect(status().isOk())
        .andExpect(
            jsonPath(
                "$.data[*].text", org.hamcrest.Matchers.hasItem(containsString("Turn number 0"))));
  }

  @Test
  void explicitPromoteAndCompactWorkOnTheirOwnAndRejectUnknownRoles() throws Exception {
    append("s-manual", "user", "First thing said in this short session.");
    append("s-manual", "assistant", "Second thing, replying to the first.");
    mvc.perform(post("/api/v1/sessions/s-manual/promote").param("userId", "jordan"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.promoted", is(2)))
        .andExpect(jsonPath("$.data.messages[0].persisted", is(true)));
    // within budget: compaction folds nothing, and says so
    mvc.perform(post("/api/v1/sessions/s-manual/compact").param("userId", "jordan"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.compacted", is(0)));
    mvc.perform(
            post("/api/v1/sessions/s-manual/messages")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Map.of("userId", "jordan", "role", "narrator", "content", "x"))))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error", containsString("role must be")));
  }

  @Autowired private com.integrallis.memory.facade.Memory memory;

  /** #294: staged memories dropped unpromoted are a number on /config, not an absence. */
  @Test
  void stagedMemoriesDroppedByAClearAreCountedOnConfig() throws Exception {
    var before = Long.parseLong(config().get("sessionStagedCleared"));
    var session =
        com.integrallis.memory.api.model.MemoryScope.of("acme", "cleared").withSession("s-gone");
    var now = java.time.Instant.now();
    memory.append(
        SessionOwner.of(session),
        session,
        com.integrallis.memory.api.model.MemoryMessage.user("I moved to Lisbon.", now));
    memory.append(
        SessionOwner.of(session),
        session,
        com.integrallis.memory.api.model.MemoryMessage.user("I build with Gradle.", now));
    memory.extract(
        session,
        (messages, at) ->
            messages.stream()
                .map(
                    m ->
                        com.integrallis.memory.api.extraction.ExtractedMemory.semantic(
                            "User said: " + m.content()))
                .toList());

    memory.clearSession(session);

    var after = config();
    org.assertj.core.api.Assertions.assertThat(Long.parseLong(after.get("sessionStagedCleared")))
        .isEqualTo(before + 2);
    org.assertj.core.api.Assertions.assertThat(after)
        .containsKeys("sessionsExpired", "sessionStagedExpired", "sessionStagedOverwritten");
  }

  private Map<String, String> config() throws Exception {
    var body = mvc.perform(get("/api/v1/config")).andReturn().getResponse().getContentAsString();
    var data = json.readTree(body).path("data");
    var out = new java.util.HashMap<String, String>();
    data.propertyNames().forEach(name -> out.put(name, data.path(name).asString()));
    return out;
  }
}
