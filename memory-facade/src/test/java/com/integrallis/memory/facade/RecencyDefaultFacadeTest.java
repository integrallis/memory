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
package com.integrallis.memory.facade;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.api.security.Principal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * A facade built with no retrieval settings ranks without recency (#842). The fixture ties the two
 * memories on fused relevance: the old one leads by meaning (cosine 1.0 against 0.95) and the
 * fresh, shorter one leads by keywords, so each takes one first and one second place and their RRF
 * scores are equal. With recency off the tie goes to the id ({@code a-old}); with recency at 0.80
 * the fresh memory's recency decides. The two positions are told apart by what recall returns.
 */
class RecencyDefaultFacadeTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "dana");
  private static final Principal DANA = Principal.user("dana", "acme");
  private static final String OLD =
      "The release train leaves every second Tuesday from platform four at noon.";
  private static final String FRESH = "Release train: Thursdays.";
  private static final String QUERY = "release train";

  private static final Embedder EMBEDDER =
      new Embedder() {
        private final Map<String, float[]> vectors =
            Map.of(
                QUERY, new float[] {1, 0, 0},
                OLD, new float[] {1, 0, 0},
                FRESH, new float[] {0.95f, 0.3122f, 0});

        @Override
        public float[] embed(String text) {
          return vectors.getOrDefault(text, new float[] {0, 0, 1}).clone();
        }

        @Override
        public int dimension() {
          return 3;
        }
      };

  private static List<String> recall(Memory memory) {
    var now = Instant.now();
    memory.remember(
        DANA,
        MemoryRecord.create(
            "a-old",
            SCOPE,
            "semantic",
            OLD,
            Map.of("authority", "HUMAN"),
            now.minus(Duration.ofDays(400))));
    memory.remember(
        DANA,
        MemoryRecord.create(
            "b-fresh", SCOPE, "semantic", FRESH, Map.of("authority", "HUMAN"), now));
    return memory.recall(DANA, SCOPE, QUERY, 2, MemoryFilter.any(), false).stream()
        .map(MemoryRecord::id)
        .toList();
  }

  @Test
  void withNoRetrievalSettingsTheMoreRelevantMemoryLeads() {
    try (var memory = Memory.builder().embedder(EMBEDDER).build()) {
      assertThat(memory.engine().settings().describe()).contains(" recency=off ");
      assertThat(recall(memory)).containsExactly("a-old", "b-fresh");
    }
  }

  @Test
  void withRecencySwitchedOnTheFreshMemoryLeads() {
    try (var memory =
        Memory.builder()
            .embedder(EMBEDDER)
            .retrieval(RetrievalSettings.defaults().withRecency(0.8))
            .build()) {
      assertThat(recall(memory)).containsExactly("b-fresh", "a-old");
    }
  }
}
