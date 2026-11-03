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

import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.matchesPattern;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.inference.FactExtractor;
import com.integrallis.memory.api.provenance.Construction;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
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
 * #55 over HTTP: {@code /config} reports the construction the engine holds, read off the extractor
 * the write path actually calls, and a scope's own stored construction when asked for one.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ConstructionConfigTest {

  static final String EXTRACTOR = "modeljars:org.example:stub-extractor:1.0.0";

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

    /** Primary and distinctly named, so the record is shown to come from the injected bean. */
    @Bean
    @Primary
    FactExtractor namedStubExtractor() {
      return new FactExtractor() {
        @Override
        public List<Fact> extract(String text) {
          return List.of();
        }

        @Override
        public String modelId() {
          return EXTRACTOR;
        }

        @Override
        public Map<String, String> promptHashes() {
          return Map.of("extractor", Construction.sha256("stub instruction"));
        }
      };
    }
  }

  @Autowired private MockMvc mvc;
  @Autowired private ObjectMapper json;

  @Test
  @DisplayName("the construction in force is reported, field by field, with its fingerprint")
  void constructionIsReported() throws Exception {
    mvc.perform(get("/api/v1/config"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.construction", matchesPattern("[0-9a-f]{64}")))
        .andExpect(jsonPath("$.data['construction.extractor.model']", is(EXTRACTOR)))
        .andExpect(
            jsonPath(
                "$.data['construction.prompt.extractor']",
                is(Construction.sha256("stub instruction"))))
        .andExpect(jsonPath("$.data['construction.index']", is("VectorCollectionIndex")))
        .andExpect(jsonPath("$.data['construction.chunking.documents']", is("client")))
        .andExpect(jsonPath("$.data['construction.schema.record']", is("v3")))
        .andExpect(jsonPath("$.data.buildCommit", matchesPattern("[0-9a-f]{40}|unknown")));
  }

  @Test
  @DisplayName("a scope reports the construction it was built under; an unwritten scope, none")
  void scopeConstructionIsReported() throws Exception {
    mvc.perform(
            post("/api/v1/memories")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Authored.body(
                            Map.of(
                                "text", "Jordan prefers email.",
                                "memoryType", "semantic",
                                "userId", "construction-reader",
                                "namespace", "provenance")))))
        .andExpect(status().isCreated());

    var current =
        json.readTree(
                mvc.perform(get("/api/v1/config")).andReturn().getResponse().getContentAsString())
            .path("data")
            .path("construction")
            .asString();

    mvc.perform(
            get("/api/v1/config")
                .param("namespace", "provenance")
                .param("userId", "construction-reader"))
        .andExpect(jsonPath("$.data.scopeConstruction", is(current)))
        .andExpect(jsonPath("$.data.scopeConstructionRevisions", is("1")))
        .andExpect(jsonPath("$.data['scopeConstruction.revision']", is("1")))
        .andExpect(jsonPath("$.data['scopeConstruction.extractor.model']", is(EXTRACTOR)));

    mvc.perform(get("/api/v1/config").param("namespace", "provenance").param("userId", "nobody"))
        .andExpect(jsonPath("$.data.scopeConstruction", is("none")))
        .andExpect(jsonPath("$.data.scopeConstructionRevisions", is("0")));
  }
}
