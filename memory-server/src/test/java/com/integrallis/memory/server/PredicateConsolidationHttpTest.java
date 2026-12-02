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
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.facade.Memory;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

/**
 * The predicate consolidation dry run (#54) over REST: with a declared vocabulary folding {@code
 * located-in} onto {@code location}, {@code GET /api/v1/memories/predicates/consolidation} answers
 * the merge and the claims that would move key, and the segment is unchanged afterwards.
 */
@SpringBootTest(
    properties = "memory.server.facts.vocabulary=src/test/resources/vocabularies/location.tsv")
@AutoConfigureMockMvc
@ActiveProfiles("test")
class PredicateConsolidationHttpTest {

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

  private static final MemoryScope SCOPE = MemoryScope.of("default", "pc-jordan");
  private static final Instant T0 = Instant.parse("2026-03-02T00:00:00Z");

  @Autowired private MockMvc mvc;
  @Autowired private Memory memory;

  private void claim(String id, String subject, String predicate, String text) {
    memory.remember(
        Principal.user("pc-jordan", "default"),
        MemoryRecord.create(
            id,
            SCOPE,
            MemoryType.SEMANTIC,
            text,
            Map.of("subject", subject, "predicate", predicate, "authority", "HUMAN"),
            T0));
  }

  @Test
  void thePlanNamesTheMergeAndTheMovesAndWritesNothing() throws Exception {
    claim("b1", "bengaluru", "location", "Bengaluru is located in Asia.");
    claim("m1", "mysuru", "located-in", "Mysuru is located in Karnataka.");
    var before = memory.since(Principal.user("pc-jordan", "default"), SCOPE, Instant.MIN);

    mvc.perform(get("/api/v1/memories/predicates/consolidation").param("userId", "pc-jordan"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.empty").value(false))
        .andExpect(jsonPath("$.data.merges", hasSize(1)))
        .andExpect(jsonPath("$.data.merges[0].members", hasSize(2)))
        .andExpect(jsonPath("$.data.moves", hasSize(1)))
        .andExpect(jsonPath("$.data.totals.predicatesBefore").value(2))
        .andExpect(jsonPath("$.data.totals.predicatesAfter").value(1))
        .andExpect(jsonPath("$.data.rendered", containsString("(dry run)")));

    assertThat(memory.since(Principal.user("pc-jordan", "default"), SCOPE, Instant.MIN))
        .isEqualTo(before);
  }

  @Test
  void aRequestWithoutAUserIsA400() throws Exception {
    mvc.perform(get("/api/v1/memories/predicates/consolidation"))
        .andExpect(status().isBadRequest());
  }
}
