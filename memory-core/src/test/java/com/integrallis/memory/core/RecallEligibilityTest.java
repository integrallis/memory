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

import com.integrallis.memory.api.inference.Reranker;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The result budget belongs to eligible memories, even when stale hits rank higher. */
class RecallEligibilityTest {
  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant CREATED = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant RETIRED = CREATED.plusSeconds(60);
  private static final Instant NOW = CREATED.plusSeconds(120);
  private static final float[] QUERY = {1, 0, 0};
  private static final int K = 2;

  private MemoryStore seeded(RetrievalSettings settings, Reranker reranker, int currentCount) {
    var store =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(3),
            new Bm25TextIndex(),
            settings,
            reranker,
            3);
    // More stale hits than the whole fixed over-fetch pool; raising k alone cannot fix this.
    for (int i = 0; i < K * settings.overFetch() + 1; i++) {
      var id = "stale-" + i;
      store.remember(
          MemoryRecord.create(id, SCOPE, MemoryType.SEMANTIC, "refund", Map.of(), CREATED), QUERY);
      store.invalidate(SCOPE, id, RETIRED);
    }
    for (int i = 0; i < currentCount; i++) {
      store.remember(
          MemoryRecord.create(
              "current-" + i,
              SCOPE,
              MemoryType.SEMANTIC,
              "refund policy now includes an updated processing schedule number " + i,
              Map.of(),
              CREATED),
          new float[] {0.8f, 0.6f, 0});
    }
    // Future evidence is also ineligible at NOW, despite its stronger semantic and lexical match.
    store.remember(
        MemoryRecord.create(
            "future", SCOPE, MemoryType.SEMANTIC, "refund", Map.of(), NOW.plusSeconds(60)),
        QUERY);
    return store;
  }

  @Test
  void semanticRecallFindsCurrentEvidenceBehindStaleHigherScoringHits() {
    try (var store = seeded(RetrievalSettings.defaults().withoutRecency(), null, K)) {
      assertThat(store.recall(SCOPE, QUERY, K, MemoryFilter.any(), NOW))
          .extracting(MemoryRecord::id)
          .containsExactlyInAnyOrder("current-0", "current-1");
    }
  }

  @Test
  void hybridRecallFiltersBeforeBothCandidateLimitsAndFusion() {
    try (var store = seeded(RetrievalSettings.defaults().withoutRecency(), null, K)) {
      assertThat(store.recall(SCOPE, "refund", QUERY, K, MemoryFilter.any(), NOW))
          .extracting(MemoryRecord::id)
          .containsExactlyInAnyOrder("current-0", "current-1");
    }
  }

  @Test
  void lexicalRecallAlsoFiltersBeforeItsCandidateLimit() {
    try (var store = seeded(RetrievalSettings.defaults().withoutRecency().lexicalOnly(), null, K)) {
      assertThat(store.recall(SCOPE, "refund", QUERY, K, MemoryFilter.any(), NOW))
          .extracting(MemoryRecord::id)
          .containsExactlyInAnyOrder("current-0", "current-1");
    }
  }

  @Test
  void anExplicitHistoricalTimeStillReturnsEvidenceValidThen() {
    try (var store = seeded(RetrievalSettings.defaults().withoutRecency(), null, K)) {
      var historical = MemoryFilter.any().validAt(CREATED.plusSeconds(1));
      assertThat(store.recall(SCOPE, QUERY, K, historical, NOW))
          .hasSize(K)
          .allSatisfy(record -> assertThat(record.id()).startsWith("stale-"));
      assertThat(store.recall(SCOPE, "refund", QUERY, K, historical, NOW))
          .hasSize(K)
          .allSatisfy(record -> assertThat(record.id()).startsWith("stale-"));
      assertThat(store.get(SCOPE, "stale-0")).isPresent();
    }
  }

  @Test
  void rerankerKeepsItsWiderEligiblePoolAndControlsTheFinalOrder() {
    var observed = new ArrayList<String>();
    Reranker reranker =
        (query, documents) -> {
          observed.addAll(documents);
          return List.of(documents.size() - 1, 0);
        };
    try (var store = seeded(RetrievalSettings.defaults().withoutRecency(), reranker, K * 3)) {
      var result = store.recall(SCOPE, "refund", QUERY, K, MemoryFilter.any(), NOW);
      assertThat(observed).hasSize(K * 3).allSatisfy(text -> assertThat(text).contains("updated"));
      assertThat(result)
          .extracting(MemoryRecord::content)
          .containsExactly(observed.getLast(), observed.getFirst());
      assertThat(store.get(SCOPE, "stale-0").orElseThrow().accessCount()).isZero();
    }
  }
}
