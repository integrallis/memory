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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Nested;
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
import tools.jackson.databind.ObjectMapper;

/**
 * #494 over HTTP, on both indexes the server offers. 90 of a user's 100 memories, one claim each
 * under a single subject, are closed by one invalidation event naming a predicate pattern, and sit
 * nearer the query than the 10 that still hold. A default search (no time given, so "valid now")
 * must return the open memories. On the vectors index, the server's default, it returned none: the
 * engine's filtered search came back short and the short answer was read as "no more results".
 */
class RecallBehindClosedRecordsHttpTest {

  private static final String USER = "crowded";

  @TestConfiguration
  static class Toys {
    /** Closed ("Old") memories point near the query; open ("Current") ones at cosine ~0.3. */
    @Bean
    Embedder embedder() {
      return new Embedder() {
        @Override
        public float[] embed(String text) {
          var v = new float[8];
          var spread = 1 + Math.floorMod(text.hashCode(), 7);
          if (text.startsWith("Old")) {
            v[0] = 1;
            v[spread] = 0.2f + 0.001f * Math.floorMod(text.hashCode(), 97);
          } else if (text.startsWith("Current")) {
            v[0] = 0.3f;
            v[spread] = 1;
          } else {
            v[0] = 1;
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

  abstract static class Fixture {

    /** The index /api/v1/config must report, so a setting that silently did nothing fails. */
    abstract String expectedIndex();

    @Autowired MockMvc mvc;
    final ObjectMapper json = new ObjectMapper();

    void write(String text, String subject, String predicate) throws Exception {
      var body = new LinkedHashMap<String, Object>();
      body.put("userId", USER);
      body.put("memoryType", "semantic");
      body.put("authority", "HUMAN");
      body.put("text", text);
      body.put("subject", subject);
      body.put("predicate", predicate);
      mvc.perform(
              post("/api/v1/memories")
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(json.writeValueAsString(body)))
          .andExpect(status().isCreated());
    }

    List<String> search(int limit) throws Exception {
      var body =
          mvc.perform(
                  post("/api/v1/memories/search")
                      .contentType(MediaType.APPLICATION_JSON)
                      .content(
                          json.writeValueAsString(
                              Map.of("query", "zebra", "userId", USER, "limit", limit))))
              .andExpect(status().isOk())
              .andReturn()
              .getResponse()
              .getContentAsString();
      var texts = new ArrayList<String>();
      for (var hit : json.readTree(body).path("data")) {
        texts.add(hit.path("text").asString());
      }
      return texts;
    }

    @Test
    void aDefaultSearchReturnsTheOpenMemoriesBehindNinetyClosedOnes() throws Exception {
      var config =
          json.readTree(
              mvc.perform(get("/api/v1/config"))
                  .andExpect(status().isOk())
                  .andReturn()
                  .getResponse()
                  .getContentAsString());
      assertThat(config.path("data").path("index").asString()).isEqualTo(expectedIndex());
      for (var i = 0; i < 90; i++) {
        write("Old note number " + i + " about the retired build", "retired-build", "step-" + i);
      }
      for (var i = 0; i < 10; i++) {
        write("Current note number " + i + " about the live build", "live-build", "step-" + i);
      }
      var closed =
          json.readTree(
              mvc.perform(
                      post("/api/v1/events")
                          .contentType(MediaType.APPLICATION_JSON)
                          .content(
                              json.writeValueAsString(
                                  Map.of(
                                      "userId", USER,
                                      "source", "ci",
                                      "subject", "retired-build",
                                      "predicate", "step-*",
                                      "reason", "SUPERSEDED",
                                      "authority", "HOOK"))))
                  .andExpect(status().isOk())
                  .andReturn()
                  .getResponse()
                  .getContentAsString());
      assertThat(closed.path("data").size()).as("claims the event closed").isEqualTo(90);

      for (var limit : new int[] {1, 5, 10}) {
        assertThat(search(limit))
            .as("search at limit %d", limit)
            .hasSize(limit)
            .allMatch(text -> text.startsWith("Current"));
      }
    }
  }

  @Nested
  @SpringBootTest(properties = {"memory.server.events.enabled=true", "memory.server.index=vectors"})
  @AutoConfigureMockMvc
  @ActiveProfiles("test")
  @Import(Toys.class)
  class OnTheVectorsIndex extends Fixture {
    @Override
    String expectedIndex() {
      return "VectorCollectionIndex";
    }
  }

  @Nested
  @SpringBootTest(properties = {"memory.server.events.enabled=true", "memory.server.index=brute"})
  @AutoConfigureMockMvc
  @ActiveProfiles("test")
  @Import(Toys.class)
  class OnTheExactScan extends Fixture {
    @Override
    String expectedIndex() {
      return "BruteForceVectorIndex";
    }
  }
}
