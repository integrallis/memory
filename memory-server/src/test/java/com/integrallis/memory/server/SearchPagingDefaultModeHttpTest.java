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
 * Pages of one search partition its results in the server's default retrieval (#699, review of
 * #719): hybrid, fused by reciprocal rank, recency off since #842 (recency on is covered by {@code
 * SearchPagingRecencyHttpTest}). Each retriever fetches a depth that grows with {@code offset +
 * limit}, and fusion over deeper rankings used to order records differently, so pages cut from
 * recalls of different depths repeated and skipped records. Two hundred memories whose order by
 * meaning is their order by words shifted by 130 make the two rankings disagree. With fusion over
 * the whole fetch, limit 15 began r100, r230 and its first page of 5 began r230, r100.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class SearchPagingDefaultModeHttpTest {

  private static final String QUESTION = "spare key";
  private static final int COUNT = 200;

  /**
   * Memory i: nearer the question by words the smaller i is (the shorter the text, the better BM25
   * ranks its one mention of the question); by meaning, the order is that shifted by 130, so r230
   * leads by meaning and is 131st by words, and r100 leads by words and is 71st by meaning: a
   * semantic fetch of 44 (limit 2) does not reach r100, one of 96 (limit 15) does.
   */
  private static String text(int i) {
    return "spare key r" + (100 + i) + " " + "filler ".repeat(i);
  }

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
          for (var i = 0; i < COUNT; i++) {
            if (text.equals(text(i))) {
              return new float[] {1, 0.002f * (Math.floorMod(i - 130, COUNT) + 1), 0};
            }
          }
          return new float[] {0, 0, 1};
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
  void pagesOfOneSearchPartitionItsResultsInTheDefaultMode() throws Exception {
    var user = "paging-default";
    for (var i = 0; i < COUNT; i++) {
      store(user, text(i));
    }
    for (var limit : List.of(2, 5)) {
      var pages = 3;
      var whole = search(user, 0, limit * pages);
      assertThat(whole).hasSize(limit * pages).doesNotHaveDuplicates();
      var paged = new ArrayList<String>();
      for (var offset = 0; offset < limit * pages; offset += limit) {
        paged.addAll(search(user, offset, limit));
      }
      assertThat(paged)
          .as("%d pages of %d against one search of %d", pages, limit, limit * pages)
          .isEqualTo(whole);
    }
  }

  private void store(String user, String text) throws Exception {
    var body = new LinkedHashMap<String, Object>();
    body.put("text", text);
    body.put("memoryType", "semantic");
    body.put("userId", user);
    body.put("authority", "HUMAN");
    mvc.perform(
            post("/api/v1/memories")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(body)))
        .andExpect(status().isCreated());
  }

  /** The record names one page returns; {@code touch} off, so no page changes the next. */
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
    var names = new ArrayList<String>();
    json.readTree(response)
        .path("data")
        .forEach(hit -> names.add(hit.path("text").asString().split(" ")[2]));
    return names;
  }
}
