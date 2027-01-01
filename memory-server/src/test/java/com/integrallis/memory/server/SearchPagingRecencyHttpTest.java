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
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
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
 * Pages of one search partition its results with recency on (#699), set here since recency is off
 * by default (#842). The route fetches {@code offset + limit} records, and recall used to re-sort
 * that window by the recency blend before cutting it, so a larger window ordered records
 * differently: a recent memory just below the first page's window jumped to the top of the second
 * page's, and one record was shown twice while another was never shown. Semantic retrieval only, so
 * the one ranking is meaning and recency.
 */
@SpringBootTest(
    properties = {"memory.server.retrieval.mode=semantic", "memory.server.retrieval.recency=0.80"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class SearchPagingRecencyHttpTest {

  private static final String QUESTION = "Where does Dana keep the spare key?";

  /** Most relevant first; every third one is new, the others a year old. */
  private static final List<String> TEXTS =
      List.of(
          "Dana keeps the key under the mat",
          "The key is in the mailbox",
          "Dana moved the key to the flowerpot",
          "Lee has a copy of the key",
          "Dana now keeps the key in her bag",
          "The landlord holds a key",
          "Dana gave the key to her sister",
          "There is no spare key");

  @TestConfiguration
  static class Vectors {
    @Bean
    Embedder embedder() {
      return new Embedder() {
        @Override
        public float[] embed(String text) {
          if (text.equals(QUESTION)) {
            return new float[] {1, 0, 0};
          }
          var i = TEXTS.indexOf(text);
          return i >= 0 ? new float[] {1, 0.08f * (i + 1), 0} : new float[] {0, 0, 1};
        }

        @Override
        public int dimension() {
          return 3;
        }
      };
    }
  }

  @Autowired private MockMvc mvc;
  @Autowired private ObjectMapper json;

  @Test
  void pagesOfOneSearchPartitionItsResultsWithRecencyOn() throws Exception {
    var user = "paging";
    var now = Instant.now();
    for (var i = 0; i < TEXTS.size(); i++) {
      var at = i % 3 == 2 ? now.minusSeconds(60) : now.minus(Duration.ofDays(400));
      store(user, TEXTS.get(i), at);
    }
    var whole = search(user, 0, 6);
    assertThat(whole).hasSize(6).doesNotHaveDuplicates();
    assertThat(whole.indexOf(TEXTS.get(2)))
        .as("recency acts: the new third memory ranks above the older second: %s", whole)
        .isLessThan(whole.indexOf(TEXTS.get(1)));
    var paged = new ArrayList<String>();
    for (var offset = 0; offset < 6; offset += 2) {
      paged.addAll(search(user, offset, 2));
    }
    assertThat(paged).as("pages at 0, 2 and 4 against limit 6").isEqualTo(whole);
  }

  private void store(String user, String text, Instant at) throws Exception {
    var body = new LinkedHashMap<String, Object>();
    body.put("text", text);
    body.put("memoryType", "semantic");
    body.put("userId", user);
    body.put("authority", "HUMAN");
    body.put("occurredAt", at.toString());
    mvc.perform(
            post("/api/v1/memories")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(body)))
        .andExpect(status().isCreated());
  }

  /** The texts one page returns; {@code touch} off, so no search changes the next one's order. */
  private List<String> search(String user, int offset, int limit) throws Exception {
    var body = new LinkedHashMap<String, Object>();
    body.put("query", QUESTION);
    body.put("userId", user);
    body.put("offset", offset);
    body.put("limit", limit);
    body.put("touch", false);
    var response =
        mvc.perform(
                post("/api/v1/memories/search")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsString(body)))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
    var texts = new ArrayList<String>();
    json.readTree(response).path("data").forEach(hit -> texts.add(hit.path("text").asString()));
    return texts;
  }
}
