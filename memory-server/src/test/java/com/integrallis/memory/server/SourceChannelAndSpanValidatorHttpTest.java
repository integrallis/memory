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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.SourceLayer;
import com.integrallis.memory.api.provenance.Validation;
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
 * #266 through the server with all three switches on: the source layer stores and cites, the source
 * channel fuses the source text into an ordinary search, and the span validator confirms a fact
 * against its source on read and records the verification.
 */
@SpringBootTest(
    properties = {
      "memory.server.admission.source-layer=true",
      "memory.server.retrieval.source-channel=true",
      "memory.server.validation.validator=source-span"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
class SourceChannelAndSpanValidatorHttpTest {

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
                  "jordan", "seat-preference", "window", "Jordan prefers window seats."));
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

  @Test
  void configReportsAllThreeSwitches() throws Exception {
    mvc.perform(get("/api/v1/config"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.admission", containsString("sourceLayer")))
        .andExpect(jsonPath("$.data.retrieval", containsString(" source")))
        .andExpect(jsonPath("$.data.validator", containsString("source-span")));
  }

  @Test
  void aSearchFusesTheSourceTextAndTheFactReadsBackConfirmedAgainstIt() throws Exception {
    var response =
        mvc.perform(
                post("/api/v1/memories")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(
                        json.writeValueAsString(
                            Authored.body(
                                Map.of(
                                    "text", TEXT, "memoryType", "semantic", "userId", "jordan")))))
            .andExpect(status().isCreated())
            .andReturn()
            .getResponse()
            .getContentAsString();
    var factId = json.readTree(response).path("data").path("id").asText();

    // The channel: an ordinary search, no type named, now carries the source text beside the fact.
    mvc.perform(
            post("/api/v1/memories/search")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Map.of(
                            "query", "window seats Lisbon Acme", "userId", "jordan", "limit", 20))))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data[*].memoryType").value(hasItem("source")))
        .andExpect(jsonPath("$.data[*].text").value(hasItem(TEXT)))
        .andExpect(jsonPath("$.data[*].text").value(hasItem("Jordan prefers window seats.")));

    // The validator: the fact's span still holds its text, so a read confirms it and says so.
    var who = Principal.user("jordan", "default");
    var scope = MemoryScope.of("default", "jordan");
    var served =
        memory.recall(
            who, scope, "window seats", 10, com.integrallis.memory.api.query.MemoryFilter.any());
    var fact = served.stream().filter(r -> r.id().equals(factId)).findFirst().orElseThrow();
    assertThat(fact.metadata())
        .containsEntry(Validation.STATUS_KEY, Validation.Outcome.CONFIRMED.name())
        .containsKey(SourceLayer.SOURCE_SPAN_KEY);
  }
}
