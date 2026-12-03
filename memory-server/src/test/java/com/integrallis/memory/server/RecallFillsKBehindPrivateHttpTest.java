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
 * #478 over HTTP, on both indexes the server offers: with agent memories private, 100 of the
 * planner's records rank above 3 of the coder's on both the embedding and the keywords, and a
 * coder's search at limit 2 returns exactly 2 of the coder's records. Each retriever used to fetch
 * only {@code limit × overFetch} (2 × 4) candidates, all the planner's, so the coder got none.
 */
class RecallFillsKBehindPrivateHttpTest {

  @TestConfiguration
  static class Toys {
    /** The planner's notes point straight at the query; the coder's sit at cosine 0.6. */
    @Bean
    Embedder embedder() {
      return new Embedder() {
        @Override
        public float[] embed(String text) {
          var v = new float[8];
          if (text.startsWith("Coder")) {
            v[0] = 0.6f;
            v[1 + Math.floorMod(text.hashCode(), 7)] = 0.8f;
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

    void write(String agent, String text) throws Exception {
      mvc.perform(
              post("/api/v1/memories")
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(
                      json.writeValueAsString(
                          Map.of(
                              "userId",
                              "fill-k",
                              "agentId",
                              agent,
                              "memoryType",
                              "semantic",
                              "text",
                              text,
                              "authority",
                              "AGENT"))))
          .andExpect(status().isCreated());
    }

    List<String> search(int limit) throws Exception {
      var body =
          mvc.perform(
                  post("/api/v1/memories/search")
                      .contentType(MediaType.APPLICATION_JSON)
                      .content(
                          json.writeValueAsString(
                              Map.of(
                                  "query",
                                  "deploy key vault",
                                  "userId",
                                  "fill-k",
                                  "agentId",
                                  "coder",
                                  "limit",
                                  limit))))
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
    void aSearchAtLimitTwoReturnsTwoOfTheCallersOwnRecords() throws Exception {
      var config =
          json.readTree(
              mvc.perform(
                      org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(
                          "/api/v1/config"))
                  .andExpect(status().isOk())
                  .andReturn()
                  .getResponse()
                  .getContentAsString());
      assertThat(config.path("data").path("index").asString()).isEqualTo(expectedIndex());
      for (var i = 0; i < 100; i++) {
        write("planner", "Planner deploy key vault deploy key vault note " + i);
      }
      write("coder", "Coder: the deploy runs on Friday.");
      write("coder", "Coder: the key rotates monthly.");
      write("coder", "Coder: the vault door sticks.");

      var found = search(2);
      assertThat(found).hasSize(2).allMatch(text -> text.startsWith("Coder"));
    }
  }

  @Nested
  @SpringBootTest(
      properties = {"memory.server.isolation.agent-private=true", "memory.server.index=vectors"})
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
  @SpringBootTest(
      properties = {"memory.server.isolation.agent-private=true", "memory.server.index=brute"})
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
