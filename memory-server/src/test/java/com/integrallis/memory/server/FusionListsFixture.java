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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * The fixture both fusion-list HTTP tests share (#68, #71): two dated memories over REST, the one
 * nearer the question by meaning neither in March 2026 nor naming Marco, the other both; semantic
 * retrieval only and recency off, so the only rankings are the semantic one and the switches.
 */
final class FusionListsFixture {

  static final String NEAR = "Cooked lasagna with Priya";
  static final String MARCH = "Cooked risotto with Marco";
  static final String QUESTION = "What did Marco and I cook in March 2026?";

  /** The properties both tests set: one retriever, no recency. */
  static final String MODE = "memory.server.retrieval.mode=semantic";

  static final String NO_RECENCY = "memory.server.retrieval.recency=off";

  private FusionListsFixture() {}

  static Embedder embedder() {
    return new Embedder() {
      @Override
      public float[] embed(String text) {
        return switch (text) {
          case NEAR, QUESTION -> new float[] {1, 0, 0};
          case MARCH -> new float[] {0.8f, 0.6f, 0};
          default -> new float[] {0, 0, 1};
        };
      }

      @Override
      public int dimension() {
        return 3;
      }
    };
  }

  static void remember(MockMvc mvc, ObjectMapper json, String user) throws Exception {
    store(mvc, json, user, NEAR, "2026-01-10T19:00:00Z", List.of("Priya"));
    store(mvc, json, user, MARCH, "2026-03-14T19:00:00Z", List.of("Marco"));
  }

  private static void store(
      MockMvc mvc, ObjectMapper json, String user, String text, String occurredAt, List<String> e)
      throws Exception {
    var body = new LinkedHashMap<String, Object>();
    body.put("text", text);
    body.put("memoryType", "episodic");
    body.put("userId", user);
    body.put("authority", "HUMAN");
    body.put("occurredAt", occurredAt);
    body.put("entities", e);
    mvc.perform(
            post("/api/v1/memories")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(body)))
        .andExpect(status().isCreated());
  }

  /** The search's {@code data}, asking for {@code explain} when {@code explain} is non-null. */
  static JsonNode search(MockMvc mvc, ObjectMapper json, String user, Boolean explain)
      throws Exception {
    var body = new LinkedHashMap<String, Object>();
    body.put("query", QUESTION);
    body.put("userId", user);
    body.put("limit", 2);
    body.put("touch", false);
    if (explain != null) {
      body.put("explain", explain);
    }
    var response =
        mvc.perform(
                post("/api/v1/memories/search")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsString(body)))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
    return json.readTree(response).path("data");
  }

  static List<String> texts(JsonNode data) {
    var texts = new ArrayList<String>();
    data.forEach(hit -> texts.add(hit.path("text").asString()));
    return texts;
  }

  static Map<String, JsonNode> byText(JsonNode data) {
    var hits = new LinkedHashMap<String, JsonNode>();
    data.forEach(hit -> hits.put(hit.path("text").asString(), hit));
    assertThat(hits).hasSize(data.size());
    return hits;
  }
}
