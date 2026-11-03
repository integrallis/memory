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
import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.Embedder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Settings that change what a result means are reported, and reported from the thing configured.
 *
 * <p>B3. Trust decides which claims may supersede which; the trunk strategy decides how much of the
 * graph reaches the reader. Both alter what a benchmark arm measured, and neither appeared in
 * {@code /config} — so an arm could not say what it ran under.
 *
 * <p>The second half matters as much as the first. On 2026-09-08 the retrieval index default moved
 * from {@code brute} to {@code vectors} and {@code /config} went on reporting {@code brute},
 * because it read the property rather than the engine. A report derived from a property is a report
 * of what someone asked for, not of what is running.
 */
@SpringBootTest(
    properties = {
      "memory.server.facts.enabled=false",
      "memory.server.trust.authoritative=payroll,hr-system",
      "memory.server.trust.untrusted=web-scrape",
      "memory.server.trunk.strategy=grow",
      "memory.server.trunk.target-claims=12"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ConfigVisibilityTest {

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

  @Test
  @DisplayName("configured trust rules are visible, by shape and not by source name")
  void trustRulesAreReported() throws Exception {
    mvc.perform(get("/api/v1/config"))
        .andExpect(status().isOk())
        // Two authoritative sources and one untrusted were declared; the counts appear.
        .andExpect(jsonPath("$.data.trust", containsString("AUTHORITATIVE=2")))
        .andExpect(jsonPath("$.data.trust", containsString("UNTRUSTED=1")))
        // A deployment's connector inventory is its own business, and this is an operator
        // endpoint. The shape of the rules is what a benchmark needs; the names are not.
        .andExpect(jsonPath("$.data.trust", org.hamcrest.Matchers.not(containsString("payroll"))));
  }

  @Test
  @DisplayName("the trunk strategy and its bounds are visible")
  void trunkStrategyIsReported() throws Exception {
    mvc.perform(get("/api/v1/config"))
        .andExpect(jsonPath("$.data.trunks", containsString("strategy=grow")))
        .andExpect(jsonPath("$.data.trunks", containsString("targetClaims=12")));
  }

  @Test
  @DisplayName("the index is reported as what the engine holds, not as what was asked for")
  void indexIsReportedFromTheEngine() throws Exception {
    // No memory.server.index property is set here, so this is the default path -- and it reports
    // a class name, which a property could not have produced.
    mvc.perform(get("/api/v1/config"))
        .andExpect(jsonPath("$.data.index", is("VectorCollectionIndex")));
  }

  @Test
  @DisplayName("an index bound to no recipe says so rather than omitting the key")
  void absentRecipeIsReportedAsNone() throws Exception {
    // This toy embedder declares no identity, so the collection records no recipe -- and an index
    // that records none cannot refuse another model's vectors, which is worth seeing.
    mvc.perform(get("/api/v1/config")).andExpect(jsonPath("$.data.embeddingRecipe", is("none")));
  }

  @Test
  @DisplayName("the construction names the extractor the write path calls: none, with facts off")
  void constructionReportsTheInstalledExtractor() throws Exception {
    // #55. Facts are off here, so the installed extractor is none() and its record says so; the
    // toy embedder names no model, and the record says so instead of repeating the tier property.
    mvc.perform(get("/api/v1/config"))
        .andExpect(jsonPath("$.data['construction.extractor.model']", is("none")))
        .andExpect(jsonPath("$.data['construction.vocabulary']", is("none")))
        .andExpect(jsonPath("$.data['construction.embedder.identity']", is("none")))
        .andExpect(jsonPath("$.data['construction.embedder.dimension']", is("8")));
  }
}
