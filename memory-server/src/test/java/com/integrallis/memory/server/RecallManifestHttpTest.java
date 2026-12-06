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

import com.integrallis.memory.api.inference.Embedder;
import java.util.HashMap;
import java.util.LinkedHashMap;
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
 * #519 over HTTP: {@code POST /api/v1/memories/search/explain} answers a search with its results
 * and the recall's manifest, and {@code /api/v1/config} reports the policy version a manifest
 * records, so an operator can tell whether a manifest was taken under the running policy.
 */
@SpringBootTest(properties = {"memory.server.isolation.agent-private=true"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(RecallManifestHttpTest.Toys.class)
class RecallManifestHttpTest {

  @TestConfiguration
  static class Toys {
    /** Notes about the release point at the query; the planner's best of all. */
    @Bean
    Embedder embedder() {
      return new Embedder() {
        @Override
        public float[] embed(String text) {
          var v = new float[8];
          if (text.contains("release")) {
            v[0] = text.startsWith("Planner") || text.startsWith("When") ? 1f : 0.8f;
            v[1 + Math.floorMod(text.hashCode(), 7)] =
                text.startsWith("Planner") || text.startsWith("When") ? 0f : 0.6f;
          } else {
            v[1 + Math.floorMod(text.hashCode(), 7)] = 1;
          }
          return v;
        }

        @Override
        public int dimension() {
          return 8;
        }
      };
    }
  }

  @Autowired MockMvc mvc;
  final ObjectMapper json = new ObjectMapper();

  String write(String user, String agent, String text) throws Exception {
    var body = new HashMap<String, Object>();
    body.put("userId", user);
    body.put("memoryType", "semantic");
    body.put("text", text);
    body.put("authority", agent == null ? "HUMAN" : "AGENT");
    if (agent != null) {
      body.put("agentId", agent);
    }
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

  JsonNode explain(Map<String, Object> request) throws Exception {
    return json.readTree(
        mvc.perform(
                post("/api/v1/memories/search/explain")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsString(request)))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString());
  }

  static Map<String, String> excludedRules(JsonNode manifest) {
    var rules = new LinkedHashMap<String, String>();
    manifest
        .path("excluded")
        .forEach(e -> rules.put(e.path("id").asString(), e.path("rule").asString()));
    return rules;
  }

  @Test
  void explainAnswersWithTheResultsAndAManifestThatNamesNoPrivateRecord() throws Exception {
    var friday = write("manifest-http", null, "The release ships Friday.");
    var notes = write("manifest-http", null, "The release notes are drafted.");
    var secret = write("manifest-http", "planner", "Planner: the release slips to Monday.");

    var request = new HashMap<String, Object>();
    request.put("query", "When does the release ship?");
    request.put("userId", "manifest-http");
    request.put("agentId", "coder");
    request.put("limit", 1);
    request.put("touch", false);
    var raw = explain(request);
    var data = raw.path("data");

    assertThat(data.path("results")).hasSize(1);
    var served = data.path("results").get(0).path("id").asString();
    assertThat(served).isIn(friday, notes);
    var manifest = data.path("manifest");
    assertThat(manifest.path("admitted")).hasSize(1);
    assertThat(manifest.path("admitted").get(0).path("id").asString()).isEqualTo(served);
    assertThat(manifest.path("admitted").get(0).path("tokens").asInt()).isPositive();
    assertThat(manifest.path("admitted").get(0).path("version").asString())
        .isEqualTo(data.path("results").get(0).path("contentHash").asString());
    var other = served.equals(friday) ? notes : friday;
    assertThat(excludedRules(manifest)).containsEntry(other, "BUDGET");
    // An agent is not told how many candidates it may not read (owner decision 2026-12-06): the
    // field is absent, not 0.
    assertThat(manifest.has("unreadable")).isFalse();
    assertThat(raw.toString()).doesNotContain(secret);
    assertThat(manifest.path("requestHash").asString()).hasSize(64);
    assertThat(manifest.path("evaluatedAt").asString()).isNotBlank();
    assertThat(manifest.path("knownAt").asString()).isNotBlank();
    assertThat(manifest.path("budget").asInt()).isEqualTo(1);

    var config =
        json.readTree(
            mvc.perform(get("/api/v1/config"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString());
    assertThat(config.path("data").path("recallPolicyVersion").asString())
        .isEqualTo(manifest.path("policyVersion").asString())
        .isNotBlank();

    // A page past the first record leaves that record out on the page's own rule, by name.
    request.put("offset", 1);
    var paged = explain(request).path("data");
    assertThat(paged.path("results")).hasSize(1);
    assertThat(paged.path("results").get(0).path("id").asString()).isEqualTo(other);
    assertThat(excludedRules(paged.path("manifest"))).containsEntry(served, "BUDGET");
    assertThat(paged.path("manifest").path("requestHash").asString())
        .isNotEqualTo(manifest.path("requestHash").asString());
  }

  @Test
  void aUserIsToldTheUnreadableCount() throws Exception {
    write("manifest-user", null, "The release ships Friday.");
    write("manifest-user", "planner", "Planner: the release slips to Monday.");
    var request = new HashMap<String, Object>();
    request.put("query", "When does the release ship?");
    request.put("userId", "manifest-user");
    request.put("limit", 2);
    request.put("touch", false);
    var manifest = explain(request).path("data").path("manifest");
    assertThat(manifest.has("unreadable")).isTrue();
    assertThat(manifest.path("unreadable").asInt()).isZero();
  }

  @Test
  void thePlainSearchResponseIsUnchanged() throws Exception {
    write("plain-search", null, "The release ships Friday.");
    var body =
        json.readTree(
            mvc.perform(
                    post("/api/v1/memories/search")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(
                            json.writeValueAsString(
                                Map.of(
                                    "query", "When does the release ship?",
                                    "userId", "plain-search"))))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString());
    assertThat(body.path("data").isArray()).isTrue();
    assertThat(body.toString()).doesNotContain("\"manifest\"");
  }
}
