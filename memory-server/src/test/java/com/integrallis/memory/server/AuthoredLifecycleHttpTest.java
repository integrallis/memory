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
 * #58 over HTTP: the authored lifecycle is written through the store endpoint, surfaced on every
 * read, retired as stale by maintenance, refused when unreadable, and stated by {@code /config}.
 */
@SpringBootTest(properties = {"memory.server.facts.enabled=false"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AuthoredLifecycleHttpTest {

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

  private org.springframework.test.web.servlet.ResultActions store(Map<String, Object> body)
      throws Exception {
    return mvc.perform(
        post("/api/v1/memories")
            .contentType(MediaType.APPLICATION_JSON)
            .content(json.writeValueAsString(Authored.body(body))));
  }

  @Test
  void theAuthoredLifecycleIsWrittenAndSurfacedOnTheRecord() throws Exception {
    var response =
        store(
                Map.of(
                    "userId", "lifecycle-a",
                    "memoryType", "semantic",
                    "text", "The runbook says to promote the replica.",
                    "status", "Draft",
                    "staleAfter", "2099-01-01"))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.data.status").value("draft"))
            .andExpect(jsonPath("$.data.staleAfter").value("2099-01-01"))
            .andExpect(jsonPath("$.data.metadata.status").value("draft"))
            .andReturn()
            .getResponse()
            .getContentAsString();
    var id = json.readTree(response).path("data").path("id").asString();

    mvc.perform(get("/api/v1/memories/semantic/" + id).param("userId", "lifecycle-a"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.status").value("draft"))
        .andExpect(jsonPath("$.data.staleAfter").value("2099-01-01"));
  }

  @Test
  void anOkfDatetimeWithAnOffsetIsAcceptedAndReturnedAsWritten() throws Exception {
    // #367: the normative OKF text makes stale_after an ISO 8601 datetime with an offset. The
    // author's spelling is kept, so +00:00 is not rewritten to Z.
    store(
            Map.of(
                "userId", "lifecycle-d",
                "memoryType", "semantic",
                "text", "The replica promotion runbook was reviewed.",
                "staleAfter", "2099-01-01T12:00:00+00:00"))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.data.staleAfter").value("2099-01-01T12:00:00+00:00"));
    store(
            Map.of(
                "userId", "lifecycle-d",
                "memoryType", "semantic",
                "text", "x",
                "staleAfter", "2099-01-01T12:00:00"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error", containsString("offset")));
  }

  @Test
  void aPassedDateIsRetiredAsStaleByMaintenanceAndLeavesSearch() throws Exception {
    store(
            Map.of(
                "userId", "lifecycle-b",
                "memoryType", "semantic",
                "text", "The office wifi password rotates monthly.",
                "staleAfter", "2000-01-01"))
        .andExpect(status().isCreated());

    mvc.perform(
            post("/api/v1/memories/maintenance")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Map.of("userId", "lifecycle-b", "deduplicate", "false"))))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.stale").value(1));

    mvc.perform(
            post("/api/v1/memories/search")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Map.of("userId", "lifecycle-b", "query", "office wifi password"))))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.length()").value(0));
  }

  @Test
  void anUnreadableStatusOrDateIsA400() throws Exception {
    store(
            Map.of(
                "userId", "lifecycle-c",
                "memoryType", "semantic",
                "text", "x",
                "status", "retired"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error", containsString("draft, stable or deprecated")));
    store(
            Map.of(
                "userId", "lifecycle-c",
                "memoryType", "semantic",
                "text", "x",
                "staleAfter", "next spring"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error", containsString("YYYY-MM-DD")));
  }

  @Test
  void configStatesThePolicy() throws Exception {
    mvc.perform(get("/api/v1/config"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.authoredLifecycle", containsString("status=surfaced")))
        .andExpect(jsonPath("$.data.authoredLifecycle", containsString("reason=STALE")))
        // #58 read time: off by default, and the description says nothing of it.
        .andExpect(jsonPath("$.data.excludeStale").value("false"))
        .andExpect(
            jsonPath(
                "$.data.authoredLifecycle", org.hamcrest.Matchers.not(containsString("recall="))));
  }

  /**
   * #58, the default: with {@code memory.server.retrieval.exclude-stale} off, a passed {@code
   * staleAfter} keeps recalling until maintenance runs, and no record is marked.
   */
  @Test
  void byDefaultAPassedDateRecallsUntilMaintenanceAndNothingIsMarked() throws Exception {
    var response =
        store(
                Map.of(
                    "userId", "lifecycle-e",
                    "memoryType", "semantic",
                    "text", "The lobby door code rotates monthly.",
                    "staleAfter", "2000-01-01"))
            .andExpect(status().isCreated())
            .andExpect(
                org.springframework.test.web.servlet.result.MockMvcResultMatchers.content()
                    .string(org.hamcrest.Matchers.not(containsString("\"stale\":"))))
            .andReturn()
            .getResponse()
            .getContentAsString();
    var id = json.readTree(response).path("data").path("id").asString();

    mvc.perform(
            post("/api/v1/memories/search")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Map.of("userId", "lifecycle-e", "query", "lobby door code"))))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.length()").value(1))
        .andExpect(jsonPath("$.data[0].id").value(id))
        .andExpect(
            org.springframework.test.web.servlet.result.MockMvcResultMatchers.content()
                .string(org.hamcrest.Matchers.not(containsString("\"stale\":"))));
    mvc.perform(get("/api/v1/memories/semantic/" + id).param("userId", "lifecycle-e"))
        .andExpect(status().isOk())
        .andExpect(
            org.springframework.test.web.servlet.result.MockMvcResultMatchers.content()
                .string(org.hamcrest.Matchers.not(containsString("\"stale\":"))));
  }
}
