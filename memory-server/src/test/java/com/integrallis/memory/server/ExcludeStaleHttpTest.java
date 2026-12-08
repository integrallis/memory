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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.Embedder;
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
 * #58, owner decision "read-time + one setting": with {@code
 * memory.server.retrieval.exclude-stale=true}, recall leaves out a memory whose authored {@code
 * staleAfter} has passed, without writing anything; a stale memory read by id is marked {@code
 * stale: true}; maintenance still journals the STALE closure; and {@code /api/v1/config} reports
 * the switch. The default (off) is pinned in {@link AuthoredLifecycleHttpTest}.
 */
@SpringBootTest(
    properties = {
      "memory.server.facts.enabled=false",
      "memory.server.retrieval.exclude-stale=true"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ExcludeStaleHttpTest {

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

  private String store(String userId, String text, String staleAfter) throws Exception {
    var body =
        staleAfter == null
            ? Map.<String, Object>of("userId", userId, "memoryType", "semantic", "text", text)
            : Map.<String, Object>of(
                "userId", userId, "memoryType", "semantic", "text", text, "staleAfter", staleAfter);
    var response =
        mvc.perform(
                post("/api/v1/memories")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsString(Authored.body(body))))
            .andExpect(status().isCreated())
            .andReturn()
            .getResponse()
            .getContentAsString();
    return json.readTree(response).path("data").path("id").asString();
  }

  private org.springframework.test.web.servlet.ResultActions search(String userId, String query)
      throws Exception {
    return mvc.perform(
        post("/api/v1/memories/search")
            .contentType(MediaType.APPLICATION_JSON)
            .content(json.writeValueAsString(Map.of("userId", userId, "query", query))));
  }

  @Test
  void recallLeavesOutAStaleMemoryAndKeepsTheOthers() throws Exception {
    var stale = store("exclude-a", "The lobby door code rotates monthly.", "2000-01-01");
    var current = store("exclude-a", "The lobby door code is printed at reception.", "2099-01-01");
    var undated = store("exclude-a", "The lobby door code opens the side gate too.", null);

    search("exclude-a", "lobby door code")
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.length()").value(2))
        .andExpect(
            jsonPath("$.data[*].id", org.hamcrest.Matchers.containsInAnyOrder(current, undated)))
        .andExpect(
            jsonPath(
                "$.data[*].id", org.hamcrest.Matchers.not(org.hamcrest.Matchers.hasItem(stale))))
        .andExpect(
            jsonPath(
                "$.data[*].stale",
                org.hamcrest.Matchers.everyItem(org.hamcrest.Matchers.is(false))));
  }

  @Test
  void aStaleMemoryReadByIdIsMarkedAndNothingWasWritten() throws Exception {
    var stale = store("exclude-b", "The visitor wifi password rotates weekly.", "2000-01-01");
    var current = store("exclude-b", "The visitor wifi network is called Lobby.", "2099-01-01");
    search("exclude-b", "visitor wifi").andExpect(status().isOk());

    mvc.perform(get("/api/v1/memories/semantic/" + stale).param("userId", "exclude-b"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.stale").value(true))
        .andExpect(jsonPath("$.data.staleAfter").value("2000-01-01"))
        // Excluded at read time only: the record is still open and carries no claim.
        .andExpect(jsonPath("$.data.validTo").value(org.hamcrest.Matchers.nullValue()))
        .andExpect(jsonPath("$.data.invalidations.length()").value(0));
    mvc.perform(get("/api/v1/memories/semantic/" + current).param("userId", "exclude-b"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.stale").value(false));
  }

  @Test
  void aSearchAsOfBeforeTheDateServesTheMemoryUnmarked() throws Exception {
    // #612: the mark is judged at the search's validAt, not at now. As of 2005 the memory is not
    // stale, so the search serves it, and must not call it stale.
    var body =
        Map.<String, Object>of(
            "userId",
            "exclude-d",
            "memoryType",
            "semantic",
            "text",
            "The badge office opens at eight.",
            "validFrom",
            "2000-01-01T00:00:00Z",
            "staleAfter",
            "2010-01-01");
    var created =
        mvc.perform(
                post("/api/v1/memories")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsString(Authored.body(body))))
            .andExpect(status().isCreated())
            .andReturn()
            .getResponse()
            .getContentAsString();
    var id = json.readTree(created).path("data").path("id").asString();

    for (var route :
        java.util.List.of("/api/v1/memories/search", "/api/v1/memories/search/explain")) {
      var results = route.endsWith("explain") ? "$.data.results" : "$.data";
      mvc.perform(
              post(route)
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(
                      json.writeValueAsString(
                          Map.of(
                              "userId",
                              "exclude-d",
                              "query",
                              "badge office",
                              "validAt",
                              "2005-01-01T00:00:00Z"))))
          .andExpect(status().isOk())
          .andExpect(jsonPath(results + "[0].id").value(id))
          .andExpect(jsonPath(results + "[0].stale").value(false));
    }
    // As of now it is stale: recall leaves it out.
    search("exclude-d", "badge office")
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.length()").value(0));
  }

  @Test
  void maintenanceStillJournalsTheStaleClosure() throws Exception {
    var stale = store("exclude-c", "The parking permit expires in spring.", "2000-01-01");

    mvc.perform(
            post("/api/v1/memories/maintenance")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(Map.of("userId", "exclude-c", "deduplicate", "false"))))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.stale").value(1));
    mvc.perform(get("/api/v1/memories/semantic/" + stale).param("userId", "exclude-c"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.invalidations[0].reason").value("STALE"));
  }

  @Test
  void configReportsTheSwitch() throws Exception {
    mvc.perform(get("/api/v1/config"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.excludeStale").value("true"))
        .andExpect(
            jsonPath("$.data.authoredLifecycle", containsString("recall=excludes-stale-at-read")));
  }
}
