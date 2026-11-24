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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.SourceLayer;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.facade.Memory;
import java.util.List;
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
 * #266, the source layer through the server with the switch on: the text facts were extracted from
 * is kept as a {@code source} record each fact cites, it is read by id or by naming its type and
 * never surfaces in an ordinary search, it is immutable, and the same text sent twice is one
 * source.
 */
@SpringBootTest(properties = "memory.server.admission.source-layer=true")
@AutoConfigureMockMvc
@ActiveProfiles("test")
class SourceLayerHttpTest {

  private static final String TEXT =
      "Jordan prefers window seats. Jordan moved to Lisbon in 2024 and works at Acme.";

  @TestConfiguration
  static class Scripted {
    @Bean
    @org.springframework.context.annotation.Primary
    com.integrallis.memory.api.inference.FactExtractor scriptedFactExtractor() {
      return text ->
          List.of(
              com.integrallis.memory.api.inference.FactExtractor.Fact.single(
                  "jordan", "seat-preference", "window", "Jordan prefers window seats."),
              com.integrallis.memory.api.inference.FactExtractor.Fact.single(
                  "jordan", "employer", "Acme", "Jordan's employer is Acme"));
    }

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
  @Autowired private Memory memory;

  private String storeText(String text) throws Exception {
    var response =
        mvc.perform(
                post("/api/v1/memories")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(
                        json.writeValueAsString(
                            Authored.body(
                                Map.of(
                                    "text", text,
                                    "memoryType", "semantic",
                                    "userId", "jordan")))))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.message", containsString("Stored 2 facts")))
            .andReturn()
            .getResponse()
            .getContentAsString();
    return json.readTree(response).path("data").path("id").asText();
  }

  @Test
  void theSwitchIsReportedOnConfig() throws Exception {
    mvc.perform(get("/api/v1/config"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.admission", containsString("sourceLayer")));
  }

  @Test
  void factsCiteTheSourceTheyWereExtractedFromAndTheSourceReadsBackVerbatim() throws Exception {
    var lastFactId = storeText(TEXT);
    var who = Principal.user("jordan", "default");
    var scope = MemoryScope.of("default", "jordan");

    var fact = memory.get(who, scope, lastFactId).orElseThrow();
    var sourceId = fact.metadata().get(SourceLayer.SOURCE_ID_KEY);
    assertThat(sourceId).isNotBlank();
    // "Jordan's employer is Acme" is the extractor's rewrite, not in the text: no span, by design.
    assertThat(fact.metadata()).doesNotContainKey(SourceLayer.SOURCE_SPAN_KEY);

    var source = memory.get(who, scope, sourceId).orElseThrow();
    assertThat(source.typeId()).isEqualTo(SourceLayer.TYPE_ID);
    assertThat(source.content()).isEqualTo(TEXT);

    // The first fact's sentence is in the text verbatim, so it carries a span that covers it.
    var cited =
        memory
            .recall(
                who, scope, "window seats", 10, com.integrallis.memory.api.query.MemoryFilter.any())
            .stream()
            .filter(r -> r.content().equals("Jordan prefers window seats."))
            .findFirst()
            .orElseThrow();
    var span =
        SourceLayer.decode(sourceId, cited.metadata().get(SourceLayer.SOURCE_SPAN_KEY))
            .orElseThrow();
    assertThat(span.covers(TEXT, "Jordan prefers window seats.")).isTrue();

    mvc.perform(get("/api/v1/memories/source/" + sourceId).param("userId", "jordan"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.text").value(TEXT));
  }

  @Test
  void aSearchNeverReturnsTheSourceUnlessItsTypeIsNamed() throws Exception {
    storeText(TEXT);

    mvc.perform(
            post("/api/v1/memories/search")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Map.of(
                            "query", "window seats Lisbon Acme", "userId", "jordan", "limit", 20))))
        .andExpect(status().isOk())
        .andExpect(
            jsonPath("$.data[*].memoryType")
                .value(org.hamcrest.Matchers.everyItem(org.hamcrest.Matchers.not("source"))))
        .andExpect(
            jsonPath("$.data[*].text")
                .value(org.hamcrest.Matchers.hasItem("Jordan prefers window seats.")));

    mvc.perform(
            post("/api/v1/memories/search")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Map.of(
                            "query", "window seats Lisbon Acme",
                            "userId", "jordan",
                            "memoryType", "source",
                            "limit", 5))))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data[0].memoryType").value("source"))
        .andExpect(jsonPath("$.data[0].text").value(TEXT));
  }

  @Test
  void aSourceIsImmutableAndTheSameTextIsOneSource() throws Exception {
    var firstFact = storeText(TEXT);
    var secondFact = storeText(TEXT);
    var who = Principal.user("jordan", "default");
    var scope = MemoryScope.of("default", "jordan");
    var sourceId =
        memory.get(who, scope, firstFact).orElseThrow().metadata().get(SourceLayer.SOURCE_ID_KEY);
    assertThat(memory.get(who, scope, secondFact).orElseThrow().metadata())
        .containsEntry(SourceLayer.SOURCE_ID_KEY, sourceId);

    mvc.perform(
            put("/api/v1/memories/source/" + sourceId)
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Authored.body(
                            Map.of(
                                "text", "rewritten", "memoryType", "source", "userId", "jordan")))))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.error", containsString("immutable")));
    assertThat(memory.get(who, scope, sourceId).orElseThrow().content()).isEqualTo(TEXT);
  }
}
