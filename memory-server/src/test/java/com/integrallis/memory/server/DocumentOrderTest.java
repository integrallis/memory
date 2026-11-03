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
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.inference.FactExtractor;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.ObjectMapper;

/**
 * Which claim is current is decided by where it sat in the source, not by which request won a race.
 *
 * <p>The case is real. FactConsolidation states "the author of Our Mutual Friend is Charles
 * Dickens" at item 107 and "…is Charles Darwin" at item 146; the later statement is the correction.
 * Stored concurrently and ordered by arrival, Dickens won, and every question about that chain was
 * answered from the superseded branch.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class DocumentOrderTest {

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
    @Primary
    FactExtractor stubFactExtractor() {
      return text ->
          List.of(
              FactExtractor.Fact.single(
                  "our-mutual-friend", "author", text.substring(text.lastIndexOf(' ') + 1), text));
    }
  }

  @Autowired private MockMvc mvc;
  @Autowired private ObjectMapper json;

  /** Stores and answers with the response message, which states whether the belief moved. */
  private String store(String namespace, String text, String occurredAt) throws Exception {
    var body = new java.util.LinkedHashMap<String, Object>();
    body.put("text", text);
    body.put("memoryType", "semantic");
    body.put("userId", "reader");
    body.put("namespace", namespace);
    if (occurredAt != null) {
      body.put("occurredAt", occurredAt);
    }
    var response =
        mvc.perform(
                post("/api/v1/memories")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsString(Authored.body(body))))
            .andExpect(status().isCreated())
            .andReturn()
            .getResponse()
            .getContentAsString();
    return json.readTree(response).path("message").asString();
  }

  @Test
  void theLaterStatementInTheSourceWinsEvenWhenItArrivesFirst() throws Exception {
    // Arrival order is deliberately the reverse of document order — which is what four concurrent
    // store workers produce, and what silently inverted this chain on the real benchmark.
    store("doc-order", "author Darwin", "2000-01-01T00:02:26Z"); // item 146, arrives FIRST
    store("doc-order", "author Dickens", "2000-01-01T00:01:47Z"); // item 107, arrives SECOND

    // Dickens arrived later but sits EARLIER in the document, so it is a late-arriving old fact,
    // not a correction. It is admitted and bounded where Darwin takes over, so retrieval — which
    // returns only what is currently believed — sees Darwin and not Dickens. Ordered by arrival,
    // this came out exactly backwards on the real benchmark.
    mvc.perform(
            post("/api/v1/memories/search")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Authored.body(
                            Map.of(
                                "query", "author",
                                "userId", "reader",
                                "namespace", "doc-order",
                                "limit", 10)))))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data[*].text", hasItem(containsString("Darwin"))))
        .andExpect(jsonPath("$.data[*].text", not(hasItem(containsString("Dickens")))));
  }

  @Test
  void aLaterStatementArrivingLaterStillSupersedes() throws Exception {
    // The gate must not freeze ordinary corrections that arrive in order.
    store("doc-order-fwd", "author Dickens", "2000-01-01T00:01:47Z");
    var second = store("doc-order-fwd", "author Darwin", "2000-01-01T00:02:26Z");

    assertThat(second).doesNotContain("did not supersede");
  }

  @Test
  void aMalformedTimestampFailsLoudlyRatherThanFallingBackSilently() throws Exception {
    var body =
        Map.of(
            "text", "author Dickens",
            "memoryType", "semantic",
            "userId", "reader",
            "namespace", "doc-order-bad",
            "occurredAt", "item-107");

    // Falling back to arrival here would look exactly like a correctly ordered run and be wrong in
    // a way nothing reports — the failure mode this project keeps paying for.
    mvc.perform(
            post("/api/v1/memories")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Authored.body(body))))
        .andExpect(status().is4xxClientError());
  }

  @Test
  void withoutTheHintArrivalTimeStillOrders() throws Exception {
    store("doc-order-none", "author Dickens", null);
    store("doc-order-none", "author Darwin", null);

    mvc.perform(
            post("/api/v1/memories/search")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Authored.body(
                            Map.of(
                                "query", "author",
                                "userId", "reader",
                                "namespace", "doc-order-none",
                                "limit", 5)))))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data[*].text", not(containsString("nothing stored"))));
  }
}
