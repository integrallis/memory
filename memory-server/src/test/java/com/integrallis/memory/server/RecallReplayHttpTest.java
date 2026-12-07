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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.Embedder;
import java.util.HashMap;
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
 * #523 over HTTP: {@code POST /api/v1/memories/search/replay} takes the request a manifest was
 * recorded for and the manifest, re-runs the search at the recorded instants without touching, and
 * answers with the replay's results, its manifest and the differences. A write after the recall is
 * not known then; a request other than the recorded one is refused.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(RecallReplayHttpTest.Toys.class)
class RecallReplayHttpTest {

  @TestConfiguration
  static class Toys {
    @Bean
    Embedder embedder() {
      return new Embedder() {
        @Override
        public float[] embed(String text) {
          var v = new float[8];
          v[text.contains("release") ? 0 : 1 + Math.floorMod(text.hashCode(), 7)] = 1;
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

  void write(String text) throws Exception {
    mvc.perform(
            post("/api/v1/memories")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Map.of(
                            "userId", "replay-http",
                            "memoryType", "semantic",
                            "text", text,
                            "authority", "HUMAN"))))
        .andExpect(status().isCreated());
  }

  JsonNode postJson(String path, Object body, int expected) throws Exception {
    return json.readTree(
        mvc.perform(
                org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsString(body)))
            .andExpect(status().is(expected))
            .andReturn()
            .getResponse()
            .getContentAsString());
  }

  @Test
  void aReplayAfterALaterWriteServesWhatWasServedAndARewrittenRequestIsRefused() throws Exception {
    write("The release ships Friday.");
    write("The release notes are drafted.");
    var request = new HashMap<String, Object>();
    request.put("query", "release");
    request.put("userId", "replay-http");
    request.put("limit", 2);
    request.put("touch", false);
    var recorded = postJson("/api/v1/memories/search/explain", request, 200).path("data");
    var manifest = recorded.path("manifest");

    write("The release release release is now.");

    var replay =
        postJson(
                "/api/v1/memories/search/replay",
                Map.of("request", request, "manifest", manifest),
                200)
            .path("data");
    assertThat(replay.path("identical").asBoolean()).isTrue();
    assertThat(replay.path("differences")).isEmpty();
    assertThat(replay.path("results")).hasSize(2);
    for (var i = 0; i < 2; i++) {
      assertThat(replay.path("results").get(i).path("id").asString())
          .isEqualTo(recorded.path("results").get(i).path("id").asString());
    }
    assertThat(replay.path("manifest").path("requestHash").asString())
        .isEqualTo(manifest.path("requestHash").asString());

    var other = new HashMap<>(request);
    other.put("limit", 3);
    var refused =
        postJson(
            "/api/v1/memories/search/replay", Map.of("request", other, "manifest", manifest), 400);
    assertThat(refused.toString()).contains("request hash");
  }

  /**
   * A recorded request that asked for #71's {@code explain} is replayed exactly as sent, so the
   * replay explains each result it serves, as the recorded search did, rather than accept the field
   * and drop it.
   */
  @Test
  void aReplayOfAnExplainedSearchExplainsEachResult() throws Exception {
    write("The release ships Friday.");
    write("The release notes are drafted.");
    var request = new HashMap<String, Object>();
    request.put("query", "release");
    request.put("userId", "replay-http");
    request.put("limit", 2);
    request.put("touch", false);
    request.put("explain", true);
    var recorded = postJson("/api/v1/memories/search/explain", request, 200).path("data");
    recorded.path("results").forEach(hit -> assertThat(hit.has("explain")).isTrue());

    var replay =
        postJson(
                "/api/v1/memories/search/replay",
                Map.of("request", request, "manifest", recorded.path("manifest")),
                200)
            .path("data");
    assertThat(replay.path("results")).hasSize(2);
    replay.path("results").forEach(hit -> assertThat(hit.has("explain")).isTrue());
  }

  @Test
  void anAgentsReplayDoesNotSayHowManyCandidatesItMayNotRead() throws Exception {
    write("The release ships Friday.");
    var request = new HashMap<String, Object>();
    request.put("query", "release");
    request.put("userId", "replay-http");
    request.put("agentId", "coder");
    request.put("limit", 2);
    request.put("touch", false);
    var manifest =
        postJson("/api/v1/memories/search/explain", request, 200).path("data").path("manifest");
    assertThat(manifest.has("unreadable")).isFalse();
    var replay =
        postJson(
                "/api/v1/memories/search/replay",
                Map.of("request", request, "manifest", manifest),
                200)
            .path("data");
    // Owner decision 2026-12-06: an agent is not told the count, on a replay either.
    assertThat(replay.path("manifest").has("unreadable")).isFalse();
    assertThat(replay.path("identical").asBoolean()).isTrue();
  }

  @Test
  void aManifestDatedInTheFutureIsRefused() throws Exception {
    write("The release ships Friday.");
    var request = new HashMap<String, Object>();
    request.put("query", "release");
    request.put("userId", "replay-http");
    request.put("limit", 2);
    request.put("touch", false);
    var manifest =
        (tools.jackson.databind.node.ObjectNode)
            postJson("/api/v1/memories/search/explain", request, 200).path("data").path("manifest");
    manifest.put("evaluatedAt", "2099-01-01T00:00:00Z");
    var refused =
        postJson(
            "/api/v1/memories/search/replay",
            Map.of("request", request, "manifest", manifest),
            400);
    assertThat(refused.toString()).contains("future");
  }
}
