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
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.Embedder;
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
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.ObjectMapper;

/**
 * #193: reading as of an instant over REST, on the facade's two axes under the facade's names on
 * every route: {@code validAt} ({@code MemoryFilter.validAt}, what was true) and {@code knownAt}
 * ({@code MemoryFilter.knownAt}, what the store held as current). Ranked, on {@code POST
 * /api/v1/memories/search}; as a set with no query, on {@code GET /api/v1/records}. Both read as
 * the principal the request names.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AsOfReadHttpTest {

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
  private final ObjectMapper json = new ObjectMapper();

  private String remember(Map<String, Object> fields) throws Exception {
    var body = new LinkedHashMap<String, Object>();
    body.put("memoryType", "semantic");
    body.put("authority", "HUMAN");
    body.putAll(fields);
    var response =
        mvc.perform(
                post("/api/v1/memories")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsString(body)))
            .andExpect(status().isCreated())
            .andReturn()
            .getResponse()
            .getContentAsString();
    return json.readTree(response).path("data").path("id").asString();
  }

  private ResultActions search(String user, String query, String... axes) throws Exception {
    var body = new LinkedHashMap<String, Object>();
    body.put("userId", user);
    body.put("query", query);
    body.put("limit", 10);
    for (var i = 0; i < axes.length; i += 2) {
      body.put(axes[i], axes[i + 1]);
    }
    return mvc.perform(
        post("/api/v1/memories/search")
            .contentType(MediaType.APPLICATION_JSON)
            .content(json.writeValueAsString(body)));
  }

  private ResultActions records(String user, String... params) throws Exception {
    MockHttpServletRequestBuilder request = get("/api/v1/records").param("userId", user);
    for (var i = 0; i < params.length; i += 2) {
      request = request.param(params[i], params[i + 1]);
    }
    return mvc.perform(request);
  }

  /** A claim stated, then corrected: Acme from January, Globex from June. */
  private String[] employment(String user) throws Exception {
    var acme =
        remember(
            Map.of(
                "userId", user,
                "text", "Jordan works at Acme.",
                "subject", "jordan",
                "predicate", "employer",
                "occurredAt", "2026-01-01T00:00:00Z"));
    var globex =
        remember(
            Map.of(
                "userId", user,
                "text", "Jordan works at Globex now.",
                "subject", "jordan",
                "predicate", "employer",
                "occurredAt", "2026-06-01T00:00:00Z"));
    return new String[] {acme, globex};
  }

  @Test
  void searchByValidTimeReadsTheReadingThatHeldThen() throws Exception {
    employment("asof-jordan");

    search("asof-jordan", "Jordan works", "validAt", "2026-03-01T00:00:00Z")
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data", hasSize(1)))
        .andExpect(jsonPath("$.data[0].text", is("Jordan works at Acme.")));
    search("asof-jordan", "Jordan works", "validAt", "2026-07-01T00:00:00Z")
        .andExpect(jsonPath("$.data", hasSize(1)))
        .andExpect(jsonPath("$.data[0].text", is("Jordan works at Globex now.")));
    search("asof-jordan", "Jordan works", "validAt", "2025-01-01T00:00:00Z")
        .andExpect(jsonPath("$.data", hasSize(0)));
  }

  @Test
  void theSetAsOfAnInstantNeedsNoQuery() throws Exception {
    var ids = employment("asof-set");

    records("asof-set", "validAt", "2026-03-01T00:00:00Z")
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data", hasSize(1)))
        .andExpect(jsonPath("$.data[0].id", is(ids[0])));
    records("asof-set", "validAt", "2026-07-01T00:00:00Z")
        .andExpect(jsonPath("$.data", hasSize(1)))
        .andExpect(jsonPath("$.data[0].id", is(ids[1])));
    // Neither axis: every version, as before.
    records("asof-set").andExpect(jsonPath("$.data", hasSize(2)));
  }

  @Test
  void knownTimeExcludesWhatWasRecordedLaterOnBothRoutes() throws Exception {
    var first = remember(Map.of("userId", "asof-known", "text", "Kim's badge number is 4471."));
    var recordedAt =
        json.readTree(
                mvc.perform(get("/api/v1/records/" + first).param("userId", "asof-known"))
                    .andReturn()
                    .getResponse()
                    .getContentAsString())
            .path("data")
            .path("createdAt")
            .asString();
    Thread.sleep(5);
    remember(Map.of("userId", "asof-known", "text", "Kim's badge expires in May."));

    search("asof-known", "Kim's badge", "knownAt", recordedAt)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data", hasSize(1)))
        .andExpect(jsonPath("$.data[0].id", is(first)));
    records("asof-known", "knownAt", recordedAt)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data", hasSize(1)))
        .andExpect(jsonPath("$.data[0].id", is(first)));
    records("asof-known", "knownAt", "2020-01-01T00:00:00Z")
        .andExpect(jsonPath("$.data", hasSize(0)));
    search("asof-known", "Kim's badge", "knownAt", "2020-01-01T00:00:00Z")
        .andExpect(jsonPath("$.data", hasSize(0)));
  }

  @Test
  void anotherUserOrTenantReadsNothingAsOfAnyInstant() throws Exception {
    employment("asof-owner");

    search("asof-mallory", "Jordan works", "validAt", "2026-03-01T00:00:00Z")
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data", hasSize(0)));
    records("asof-mallory", "validAt", "2026-03-01T00:00:00Z")
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data", hasSize(0)));
    records("asof-owner", "validAt", "2026-03-01T00:00:00Z", "namespace", "globex")
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data", hasSize(0)));
  }

  @Test
  void theRenamedAsOfIsRefusedRatherThanSilentlyIgnored() throws Exception {
    employment("asof-renamed");

    // Unknown search fields are ignored for the harness adapters; this one was a working switch
    // under another name, and ignoring it would answer "now" to a question about March.
    search("asof-renamed", "Jordan works", "asOf", "2026-03-01T00:00:00Z")
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error", containsString("validAt")))
        .andExpect(jsonPath("$.error", containsString("knownAt")));
  }

  @Test
  void aMalformedInstantIsABadRequestNamingTheParameter() throws Exception {
    search("asof-bad", "anything", "validAt", "last tuesday")
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error", containsString("validAt")));
    search("asof-bad", "anything", "knownAt", "2026-13-01T00:00:00Z")
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error", containsString("knownAt")));
    records("asof-bad", "validAt", "2026-01-01")
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error", containsString("validAt")));
    records("asof-bad", "knownAt", "soon")
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error", containsString("knownAt")));
    mvc.perform(get("/api/v1/records").param("validAt", "2026-01-01T00:00:00Z"))
        .andExpect(status().isBadRequest());
  }
}
