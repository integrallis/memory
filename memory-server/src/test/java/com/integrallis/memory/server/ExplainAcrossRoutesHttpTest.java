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
 * #71's {@code explain} beside the routes it shares a pipeline with (review of #603): under {@code
 * memory.server.retrieval.exclude-stale} an explained search keeps each result's read-time {@code
 * stale} mark (#58), and {@code /api/v1/memories/context} (#73), which packs the same page, refuses
 * {@code explain} rather than accept it and say nothing.
 */
@SpringBootTest(
    properties = {
      "memory.server.facts.enabled=false",
      "memory.server.retrieval.exclude-stale=true",
      "memory.server.retrieval.recency=off"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ExplainAcrossRoutesHttpTest {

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

  private void store(String user, String text, String staleAfter) throws Exception {
    var body = new LinkedHashMap<String, Object>();
    body.put("userId", user);
    body.put("memoryType", "semantic");
    body.put("text", text);
    body.put("occurredAt", "1998-01-01T00:00:00Z");
    if (staleAfter != null) {
      body.put("staleAfter", staleAfter);
    }
    mvc.perform(
            post("/api/v1/memories")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Authored.body(body))))
        .andExpect(status().isCreated());
  }

  private JsonNode call(String path, Map<String, Object> body, int status) throws Exception {
    var response =
        mvc.perform(
                org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsString(body)))
            .andExpect(status().is(status))
            .andReturn()
            .getResponse()
            .getContentAsString();
    return json.readTree(response);
  }

  /**
   * Asked as of 1999, a memory whose staleAfter (2000) has since come is served, and marked as of
   * the search's validAt (#612): not stale then, so unmarked, as is the other; the same search with
   * explain marks every result exactly as without it. Before #612 the first was marked stale as of
   * now, though the search served it as current.
   */
  @Test
  void anExplainedSearchKeepsEachResultsStaleMark() throws Exception {
    store("stale-explain", "The parking permit renews every January.", "2000-01-01");
    store("stale-explain", "The parking permit sits in the glovebox.", "2099-01-01");
    var plainBody = new LinkedHashMap<String, Object>();
    plainBody.put("userId", "stale-explain");
    plainBody.put("query", "parking permit");
    plainBody.put("validAt", "1999-06-01T00:00:00Z");
    plainBody.put("touch", false);
    var plain = call("/api/v1/memories/search", plainBody, 200).path("data");
    var explainedBody = new LinkedHashMap<>(plainBody);
    explainedBody.put("explain", true);
    var explained = call("/api/v1/memories/search", explainedBody, 200).path("data");

    assertThat(plain.size()).isEqualTo(2);
    assertThat(explained.size()).isEqualTo(2);
    var marks = new LinkedHashMap<String, String>();
    plain.forEach(hit -> marks.put(hit.path("id").asString(), hit.path("stale").toString()));
    assertThat(marks.values())
        .as("the read-time marks")
        .containsExactlyInAnyOrder("false", "false");
    explained.forEach(
        hit -> {
          assertThat(hit.has("explain")).isTrue();
          assertThat(hit.path("stale").toString())
              .as("stale of " + hit.path("text").asString())
              .isEqualTo(marks.get(hit.path("id").asString()));
        });
  }

  /** /context packs the page; explain describes a search's results, so /context refuses it. */
  @Test
  void theContextRouteRefusesExplainAndIsUnchangedWithout() throws Exception {
    store("context-explain", "The standup is at ten in the small room.", null);
    var body = new LinkedHashMap<String, Object>();
    body.put("userId", "context-explain");
    body.put("query", "standup");
    var packed = call("/api/v1/memories/context", body, 200);
    assertThat(packed.toString()).doesNotContain("explain").contains("The standup is at ten");

    var withFalse = new LinkedHashMap<>(body);
    withFalse.put("explain", false);
    assertThat(call("/api/v1/memories/context", withFalse, 200).path("data"))
        .isEqualTo(packed.path("data"));

    var withTrue = new LinkedHashMap<>(body);
    withTrue.put("explain", true);
    assertThat(call("/api/v1/memories/context", withTrue, 400).toString())
        .contains("explain")
        .contains("/search");
  }
}
