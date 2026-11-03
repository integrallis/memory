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
import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.inference.Summarizer;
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
 * The LRU serving path end to end over HTTP: chunks stream in, the tier derives summaries through
 * the same admission path, the flush endpoint closes the tail, and the summary tier is reachable
 * through the ordinary search API by memory type — which is exactly how the benchmark harness
 * fetches constructed understanding instead of top-k leaves.
 */
@SpringBootTest(
    properties = {
      "memory.server.consolidation.enabled=true",
      "memory.server.consolidation.section-size=2",
      "memory.server.consolidation.arc-size=2"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ConsolidationFlowTest {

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

    @Bean
    Summarizer summarizer() {
      return (texts, instruction) ->
          "TIERSUMMARY covering "
              + texts.size()
              + " parts: "
              + String.join(
                  " | ",
                  texts.stream().map(t -> t.substring(0, Math.min(20, t.length()))).toList());
    }
  }

  @Autowired private MockMvc mvc;
  @Autowired private ObjectMapper json;

  private void store(int i) throws Exception {
    mvc.perform(
            post("/api/v1/memories")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Authored.body(
                            Map.of(
                                "text", "Chapter " + i + " of the novel, where events unfold.",
                                "memoryType", "semantic",
                                "userId", "reader",
                                "namespace", "lru")))))
        .andExpect(status().isCreated());
  }

  @Test
  void chunksBecomeAServableSummaryTier() throws Exception {
    for (var i = 1; i <= 5; i++) {
      store(i);
    }

    // Flush closes the tail (chunk 5) and refreshes the global.
    mvc.perform(
            post("/api/v1/memories/consolidate")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Authored.body(Map.of("userId", "reader", "namespace", "lru")))))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data", hasSize(greaterThanOrEqualTo(1))));

    // The constructed understanding is served through the ordinary search API, by type.
    mvc.perform(
            post("/api/v1/memories/search")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Authored.body(
                            Map.of(
                                "query", "TIERSUMMARY covering",
                                "userId", "reader",
                                "namespace", "lru",
                                "memoryType", "summary.global",
                                "limit", 5)))))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data", hasSize(1)))
        .andExpect(jsonPath("$.data[0].text", containsString("TIERSUMMARY")));
  }

  @Test
  void askingForATypeReturnsThatTypeEvenWhenItIsRareInTheSegment() throws Exception {
    // The case above passes even with a broken filter, because its query quotes the summary's own
    // wording and so ranks it first anyway. The real one does not: a novel is mostly raw chunks, a
    // reader's question shares no wording with a generated summary, and the summaries have to be
    // *selected* rather than merely out-rank 400 chapters. Filtering after retrieval cannot do
    // that — it returns whatever of the type survived an unfiltered top-k, which measured as zero
    // for three of ten novels on 2026-09-04 and read as "nothing was stored".
    for (var i = 1; i <= 20; i++) {
      store(i);
    }
    mvc.perform(
            post("/api/v1/memories/consolidate")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Authored.body(Map.of("userId", "reader", "namespace", "lru")))))
        .andExpect(status().isOk());

    // The query deliberately matches the chapters' own wording, which the section summaries only
    // echo, so the raw chunks out-rank every summary. Asking for three sections must then yield
    // three: filtering after retrieval returns only those that survived an unfiltered top-three,
    // which is normally none, while narrowing retrieval selects from the sections themselves. The
    // limit stays well under how many sections this fixture builds, so the test asserts the
    // property and not a count that consolidation arithmetic could quietly change.
    mvc.perform(
            post("/api/v1/memories/search")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Authored.body(
                            Map.of(
                                "query", "Chapter of the novel where events unfold",
                                "userId", "reader",
                                "namespace", "lru",
                                "memoryType", "summary.section",
                                "limit", 3)))))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data", hasSize(3)))
        .andExpect(jsonPath("$.data[*].memoryType", everyItem(is("summary.section"))));
  }
}
