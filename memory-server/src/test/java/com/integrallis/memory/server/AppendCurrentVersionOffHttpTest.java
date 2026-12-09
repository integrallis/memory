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
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.Embedder;
import java.util.ArrayList;
import java.util.LinkedHashMap;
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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * #520, the default: with {@code memory.server.retrieval.append-current-version} off, a recall as
 * of a past {@code validAt} serves the historical record alone, unmarked, and the packed context
 * carries no annotation, as before the switch existed. {@link AppendCurrentVersionHttpTest} is the
 * same recall with the switch on.
 */
@SpringBootTest(properties = {"memory.server.facts.enabled=false"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AppendCurrentVersionOffHttpTest {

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
  }

  @Autowired private MockMvc mvc;
  @Autowired private ObjectMapper json;
  @Autowired private com.integrallis.memory.facade.Memory memory;
  @Autowired private Embedder embedder;

  private String remember(String user, String text, String validFrom) throws Exception {
    var body = new LinkedHashMap<String, Object>();
    body.put("userId", user);
    body.put("memoryType", "semantic");
    body.put("authority", "HUMAN");
    body.put("text", text);
    body.put("subject", "release train");
    body.put("predicate", "departs on");
    body.put("validFrom", validFrom);
    var created =
        mvc.perform(
                post("/api/v1/memories")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsString(body)))
            .andExpect(status().isCreated())
            .andReturn()
            .getResponse()
            .getContentAsString();
    return json.readTree(created).path("data").path("id").asString();
  }

  private JsonNode answer(String route, Map<String, Object> body) throws Exception {
    return json.readTree(
        mvc.perform(
                post(route)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsString(body)))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString());
  }

  @Test
  void aRecallAsOfThePastServesTheHistoricalRecordAloneAndUnmarked() throws Exception {
    var user = "acv-off";
    var old = remember(user, "The release train departs on Tuesday.", "2000-01-01T00:00:00Z");
    var now = remember(user, "The release train departs on Thursday.", "2020-01-01T00:00:00Z");
    var search =
        Map.<String, Object>of(
            "userId",
            user,
            "query",
            "When does the release train depart?",
            "limit",
            10,
            "validAt",
            "2010-01-01T00:00:00Z");

    var results = answer("/api/v1/memories/search", search).path("data");
    var ids = new ArrayList<String>();
    results.forEach(result -> ids.add(result.path("id").asString()));
    assertThat(ids).containsExactly(old);
    assertThat(results.get(0).path("metadata").path("supersededBy").asString()).isEqualTo(now);
    assertThat(results.get(0).path("metadata").has("currentVersion")).isFalse();

    var context = answer("/api/v1/memories/context", search).path("data").path("text").asString();
    assertThat(context).contains("Tuesday").doesNotContain("Thursday").doesNotContain("current");
  }

  /**
   * A record stored with the marks (a raw engine write, or one from before the keys were reserved)
   * is an ordinary result with the switch off: it keeps its place in /search and /context, and
   * neither serves nor renders the stored marks.
   */
  @Test
  void aRecordStoredWithTheMarksIsAnOrdinaryResult() throws Exception {
    var user = "acv-off-legacy";
    var real = remember(user, "The release train departs on Tuesday.", "2000-01-01T00:00:00Z");
    var namespace =
        json.readTree(
                mvc.perform(get("/api/v1/memories/semantic/" + real).param("userId", user))
                    .andReturn()
                    .getResponse()
                    .getContentAsString())
            .path("data")
            .path("namespace")
            .asString();
    var text = "The release train timetable is pinned by the door.";
    memory
        .engine()
        .remember(
            com.integrallis.memory.api.model.MemoryRecord.create(
                "legacy-" + user,
                com.integrallis.memory.api.model.MemoryScope.of(namespace, user),
                "semantic",
                text,
                Map.of("currentVersionOf", "someone-else", "currentVersion", "someone-else"),
                java.time.Instant.now()),
            embedder.embed(text));
    var search =
        Map.<String, Object>of("userId", user, "query", "release train timetable", "limit", 10);

    var results = answer("/api/v1/memories/search", search).path("data");
    var ids = new ArrayList<String>();
    results.forEach(result -> ids.add(result.path("id").asString()));
    assertThat(ids).contains("legacy-" + user);
    assertThat(json.writeValueAsString(results)).doesNotContain("someone-else");
    var context = answer("/api/v1/memories/context", search).path("data").path("text").asString();
    assertThat(context).contains("timetable").doesNotContain("someone-else");
  }

  @Test
  void configReportsTheSwitchOff() throws Exception {
    mvc.perform(get("/api/v1/config"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.appendCurrentVersion").value("false"));
  }
}
