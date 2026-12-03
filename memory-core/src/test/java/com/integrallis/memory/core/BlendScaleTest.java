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
package com.integrallis.memory.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.BlendNormalisation;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The recency and importance blends weigh a relevance score against a [0, 1] value, and the weight
 * is calibrated for a cosine similarity. Hybrid recall hands them a reciprocal-rank-fusion score
 * (0.5, 0.333, 0.25, ...) instead, and lexical-only recall a raw BM25 score, so one setting makes a
 * different trade on each route (class 2, scale and unit).
 *
 * <p>Each case holds the lexical leg empty (the query text matches nothing), so hybrid and
 * semantic-only recall have the same evidence; only the scale the blend sees differs.
 */
class BlendScaleTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant NOW = Instant.parse("2026-06-01T00:00:00Z");

  private static List<String> order(RetrievalSettings settings, boolean importantB) {
    var store =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(2),
            new Bm25TextIndex(),
            settings);
    try {
      // A: the closer match (cosine 0.995), a year old. B: a weaker match (cosine 0.6), new.
      var a =
          MemoryRecord.create(
              "a",
              SCOPE,
              MemoryType.SEMANTIC,
              "alpha note",
              Map.of(),
              NOW.minus(Duration.ofDays(365)));
      store.remember(importantB ? a.withImportance(0.0) : a, new float[] {1f, 0.1f});
      var b = MemoryRecord.create("b", SCOPE, MemoryType.SEMANTIC, "beta note", Map.of(), NOW);
      store.remember(importantB ? b.withImportance(1.0) : b, new float[] {0.6f, 0.8f});
      return store
          .recall(SCOPE, "zzz", new float[] {1, 0}, 2, MemoryFilter.any(), NOW, false)
          .stream()
          .map(MemoryRecord::id)
          .toList();
    } finally {
      store.close();
    }
  }

  @Test
  void theRecencyWeightMakesTheSameTradeOnHybridAsOnSemanticRecall() {
    // The server's default: hybrid, recency 0.80 on relevance.
    var hybrid = RetrievalSettings.defaults().hybrid().withRecency(0.8);
    var semantic = RetrievalSettings.defaults().semanticOnly().withRecency(0.8);

    assertThat(order(hybrid, false)).isEqualTo(order(semantic, false));
  }

  @Test
  void theImportanceWeightMakesTheSameTradeOnHybridAsOnSemanticRecall() {
    var hybrid = RetrievalSettings.defaults().hybrid().withoutRecency().withImportance(0.25);
    var semantic =
        RetrievalSettings.defaults().semanticOnly().withoutRecency().withImportance(0.25);

    assertThat(order(hybrid, true)).isEqualTo(order(semantic, true));
  }

  /**
   * Each normalisation's documented order on this fixture (#226), worked by hand from the blend
   * {@code w·relevance + (1 − w)·recency}. A's recency is about 0.0001 (a year old against 30- and
   * 7-day half-lives), B's is 1. The lexical leg is empty, so hybrid recall has one ranking and,
   * since #377, fuses nothing: relevance is the cosine on both routes, A 0.995037, B 0.6.
   *
   * <ul>
   *   <li>w 0.8. RAW: A 0.796, B 0.680. MAX: A 0.800, B 0.682. RANK: A 0.800, B 0.200. All [A, B].
   *   <li>w 0.7. RAW: A 0.697, B 0.720. MAX: A 0.700, B 0.722. Both [B, A]. RANK: A 0.700, B 0.300,
   *       so [A, B]: only the order of the scores counts, not the cosine gap.
   *   <li>w 0.716, the narrow band where dividing by A's 0.995 is enough to decide it. RAW: A
   *       0.71245, B 0.71360, so [B, A]. MAX: A 0.71603, B 0.71574, so [A, B].
   * </ul>
   */
  @Test
  void eachNormalisationProducesItsDocumentedOrder() {
    for (var route :
        List.of(
            RetrievalSettings.defaults().hybrid(), RetrievalSettings.defaults().semanticOnly())) {
      for (var mode : BlendNormalisation.values()) {
        assertThat(order(route.withRecency(0.8).withBlendNormalisation(mode), false))
            .as("w=0.8 %s %s", route.describe(), mode)
            .containsExactly("a", "b");
      }
      var w07 = route.withRecency(0.7);
      assertThat(order(w07.withBlendNormalisation(BlendNormalisation.RAW), false))
          .containsExactly("b", "a");
      assertThat(order(w07.withBlendNormalisation(BlendNormalisation.MAX), false))
          .containsExactly("b", "a");
      assertThat(order(w07.withBlendNormalisation(BlendNormalisation.RANK), false))
          .containsExactly("a", "b");

      var w0716 = route.withRecency(0.716);
      assertThat(order(w0716.withBlendNormalisation(BlendNormalisation.RAW), false))
          .containsExactly("b", "a");
      assertThat(order(w0716.withBlendNormalisation(BlendNormalisation.MAX), false))
          .containsExactly("a", "b");
    }
  }

  /**
   * The transform itself on the scales the issue names: reciprocal-rank-fusion scores, whose top is
   * 0.5 when one retriever alone ranks it first, and BM25 scores, which exceed 1.
   */
  @Test
  void eachNormalisationMapsRrfAndBm25ScoresAsDocumented() {
    double[] rrf = {0.5, 1.0 / 3, 0.25, 0.25};
    double[] bm25 = {7.5, 3.0, 1.5};

    assertThat(normalise(BlendNormalisation.RAW, rrf)).containsExactly(rrf);
    assertThat(normalise(BlendNormalisation.MAX, rrf))
        .containsExactly(new double[] {1.0, 2.0 / 3, 0.5, 0.5}, within(1e-12));
    assertThat(normalise(BlendNormalisation.RANK, rrf))
        .containsExactly(new double[] {1.0, 2.0 / 3, 1.0 / 3, 1.0 / 3}, within(1e-12));

    assertThat(normalise(BlendNormalisation.RAW, bm25)).containsExactly(bm25);
    assertThat(normalise(BlendNormalisation.MAX, bm25))
        .containsExactly(new double[] {1.0, 0.4, 0.2}, within(1e-12));
    assertThat(normalise(BlendNormalisation.RANK, bm25))
        .containsExactly(new double[] {1.0, 0.5, 0.0}, within(1e-12));

    assertThat(normalise(BlendNormalisation.RANK, new double[] {0.3})).containsExactly(1.0);
    assertThat(normalise(BlendNormalisation.MAX, new double[] {0.0, 0.0}))
        .containsExactly(0.0, 0.0);
  }

  private static double[] normalise(BlendNormalisation mode, double[] scores) {
    try (var store =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(2),
            new Bm25TextIndex(),
            RetrievalSettings.defaults().withBlendNormalisation(mode))) {
      return store.normalizeRelevance(scores);
    }
  }

  @Test
  void maxIsTheDefaultAndOnlyOtherModesAreDescribed() {
    var defaults = RetrievalSettings.defaults();

    assertThat(defaults.blendNormalisation()).isEqualTo(BlendNormalisation.MAX);
    assertThat(defaults.withBlendNormalisation(BlendNormalisation.MAX).describe())
        .isEqualTo(defaults.describe())
        .doesNotContain("blend=");
    assertThat(defaults.withBlendNormalisation(BlendNormalisation.RAW).describe())
        .endsWith(" blend=raw");
    assertThat(defaults.withBlendNormalisation(BlendNormalisation.RANK).describe())
        .endsWith(" blend=rank");
  }
}
