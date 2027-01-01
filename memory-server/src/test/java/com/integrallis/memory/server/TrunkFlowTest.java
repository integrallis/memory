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
import static org.hamcrest.Matchers.hasSize;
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
 * Claims compacted into trunks, and served through the ordinary search API.
 *
 * <p>The assertion that matters is the last one: a question naming only the first entity in a chain
 * retrieves a single record that already contains the far end of it. That is the whole claim of
 * trunk compaction — the hop happens at write time, so retrieval does not have to walk and the
 * model does not have to be handed a pile of evidence to assemble.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class TrunkFlowTest {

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

    /**
     * Claim shape reaches the store through extraction, which is the only path that sets it, so the
     * test supplies claims rather than a model. Primary and distinctly named on purpose: a bean
     * this test was silently outvoted by once already, and the run then measured the fallback path
     * while reading as though it had measured this one.
     */
    @Bean
    @Primary
    FactExtractor stubFactExtractor() {
      return text ->
          switch (text) {
            case "Igor of Kiev married Olga of Kiev." ->
                List.of(FactExtractor.Fact.single("igor-of-kiev", "spouse", "Olga of Kiev", text));
            case "Olga of Kiev died in Rodez." ->
                List.of(FactExtractor.Fact.single("olga-of-kiev", "death-place", "Rodez", text));
            default -> List.of();
          };
    }
  }

  @Autowired private MockMvc mvc;
  @Autowired private ObjectMapper json;

  private void store(String text) throws Exception {
    mvc.perform(
            post("/api/v1/memories")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Authored.body(
                            Map.of(
                                "text", text,
                                "memoryType", "semantic",
                                "userId", "reader",
                                "namespace", "trunks")))))
        .andExpect(status().isCreated());
  }

  /**
   * #656: the optimistic trunk embedding's counters reach {@code /config}, read from the facade
   * that counts them, and the attempt limit beside them.
   */
  @Test
  void trunkEmbeddingCountersAreOnConfig(@Autowired com.integrallis.memory.facade.Memory memory)
      throws Exception {
    mvc.perform(
            org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(
                "/api/v1/config"))
        .andExpect(status().isOk())
        .andExpect(
            jsonPath("$.data.trunkEmbeddingRetries")
                .value(String.valueOf(memory.trunkEmbeddingRetries())))
        .andExpect(
            jsonPath("$.data.trunkEmbeddingLockFallbacks")
                .value(String.valueOf(memory.trunkEmbeddingLockFallbacks())))
        .andExpect(
            jsonPath("$.data.trunkRebuildDeferrals")
                .value(String.valueOf(memory.trunkRebuildDeferrals())))
        .andExpect(
            jsonPath("$.data.trunkRebuildForcedAnchors")
                .value(String.valueOf(memory.trunkRebuildForcedAnchors())))
        .andExpect(
            jsonPath("$.data.trunkRebuildMaxDeferrals")
                .value(String.valueOf(com.integrallis.memory.facade.Memory.MAX_TRUNK_DEFERRALS)))
        .andExpect(
            jsonPath("$.data.trunkEmbeddingMaxAttempts")
                .value(
                    String.valueOf(
                        com.integrallis.memory.facade.Memory.MAX_TRUNK_EMBEDDING_ATTEMPTS)));
  }

  @Test
  void claimsCompactIntoATrunkThatCarriesTheFarEndOfTheChain() throws Exception {
    store("Igor of Kiev married Olga of Kiev.");
    store("Olga of Kiev died in Rodez.");

    mvc.perform(
            post("/api/v1/memories/trunks")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Authored.body(Map.of("userId", "reader", "namespace", "trunks")))))
        .andExpect(status().isOk())
        // Two trunks, not one: trunks overlap, so each entity anchors its own. Partitioning gave
        // one trunk and split every multi-hop chain, which is the defect E40 records.
        .andExpect(jsonPath("$.data", hasSize(2)));

    // The question names Igor and nothing else. A flat search over claims would return the marriage
    // and leave the death unreachable; the trunk holds both, so one hit answers the whole chain.
    mvc.perform(
            post("/api/v1/memories/search")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Authored.body(
                            Map.of(
                                "query", "where did the spouse of Igor of Kiev die",
                                "userId", "reader",
                                "namespace", "trunks",
                                "memoryType", "trunk",
                                "limit", 5)))))
        .andExpect(status().isOk())
        // The property that matters is unchanged and is the whole point: the trunk anchored on the
        // entity the question names carries the far end of the chain too.
        .andExpect(jsonPath("$.data[0].text", containsString("spouse: Olga of Kiev")))
        .andExpect(jsonPath("$.data[0].text", containsString("death-place: Rodez")));
  }
}
