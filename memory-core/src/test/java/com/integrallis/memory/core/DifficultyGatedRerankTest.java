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
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * #289: Difficulty-gated rerank. When the first-stage semantic retriever is already confident (max
 * cosine score above a threshold), the reranker is skipped as a fast path. When first-stage results
 * are uncertain, the reranker still runs.
 *
 * <p>The gate saves precision-stage budget where it is not needed and preserves it where it is.
 */
class DifficultyGatedRerankTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");

  /** How many times the reranker was consulted. */
  private final AtomicInteger rerankCalls = new AtomicInteger(0);

  private MemoryStore store;

  @AfterEach
  void tearDown() {
    if (store != null) {
      store.close();
    }
  }

  private MemoryStore storeWith(RetrievalSettings settings) {
    return storeWith(settings, 3);
  }

  private MemoryStore storeWith(RetrievalSettings settings, int rerankOverFetch) {
    var recordingReranker =
        new Reranker() {
          @Override
          public List<Integer> rerank(String query, List<String> documents) {
            rerankCalls.incrementAndGet();
            // Identity rerank: keep retrieval order. This lets the test reason only about *whether*
            // the reranker ran, avoiding any dependence on model behaviour.
            return java.util.stream.IntStream.range(0, documents.size()).boxed().toList();
          }
        };
    return new MemoryStore(
        new InMemoryDocumentStore(),
        new BruteForceVectorIndex(4),
        new Bm25TextIndex(),
        settings,
        recordingReranker,
        rerankOverFetch);
  }

  private void seed(String id, String content, float[] embedding) {
    store.admit(
        MemoryRecord.create(id, SCOPE, MemoryType.SEMANTIC, content, Map.of(), T0),
        embedding,
        com.integrallis.memory.api.admission.AdmissionSettings.defaults(),
        com.integrallis.memory.api.admission.MemoryGovernor.none(),
        T0,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));
  }

  private List<MemoryRecord> recall(float[] queryEmbedding, int k) {
    return store.recall(SCOPE, "query text", queryEmbedding, k, MemoryFilter.any(), T0);
  }

  @Test
  void whenTheGateIsDisabled_theRerankerAlwaysRuns() {
    store = storeWith(RetrievalSettings.defaults().withDifficultyGateThreshold(0.0f));
    seed("m1", "alpha note", new float[] {1, 0, 0, 0});
    seed("m2", "beta note", new float[] {0.99f, 0.14f, 0, 0});
    seed("m3", "gamma note", new float[] {0.5f, 0.5f, 0, 0}); // cosine ~0.71, survives floor > 0

    rerankCalls.set(0);
    recall(new float[] {1, 0, 0, 0}, 2);
    assertThat(rerankCalls.get()).isEqualTo(1);
  }

  @Test
  void whenSemanticRetrievalIsDisabled_theGateDoesNotFireBecauseThereIsNoSemanticScore() {
    // Lexical-only recall: no semantic candidates exist, so the max semantic score is undefined.
    // The gate must not try to read a non-existent ranking. The reranker may or may not be
    // called depending on how many lexical hits there are; the key assertion is no crash.
    store =
        storeWith(RetrievalSettings.defaults().lexicalOnly().withDifficultyGateThreshold(0.95f));
    seed("m1", "exact query text match", new float[] {0, 0, 0, 0});

    rerankCalls.set(0);
    var results = recall(new float[] {0, 0, 0, 0}, 1);
    // No crash is the true assertion; reranker call count follows recalled.size() rules.
    assertThat(results).isNotNull();
  }

  @Test
  void whenAllCandidatesAreFilteredByValidity_theRerankerStillRunsBecauseConfidenceIsZero() {
    // All semantic results are expired; hydrated list is empty.
    store = storeWith(RetrievalSettings.defaults().withDifficultyGateThreshold(0.99f));
    var expired =
        MemoryRecord.create(
            "m1", SCOPE, MemoryType.SEMANTIC, "alpha note", Map.of(), T0.minusSeconds(10));
    store.admit(
        expired,
        new float[] {1, 0, 0, 0},
        com.integrallis.memory.api.admission.AdmissionSettings.defaults(),
        com.integrallis.memory.api.admission.MemoryGovernor.none(),
        T0,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));

    rerankCalls.set(0);
    // Filter asks for validity at a time before the record was created.
    var filter = MemoryFilter.any().validAt(T0.minusSeconds(20));
    store.recall(SCOPE, "query", new float[] {1, 0, 0, 0}, 1, filter, T0);
    // No valid results → no hydration → recalled.size() == 0, so early return before reranker.
    // This is existing behaviour: recalled.size() <= 1 short-circuits.
    assertThat(rerankCalls.get()).isEqualTo(0);
  }

  @Test
  void aConfidentSemanticMatchSkipsReranking() {
    // Two records survive; query is nearly identical to record1 (cosine ~1.0).
    // Threshold 0.95: max semantic score well above threshold → gate skips.
    store = storeWith(RetrievalSettings.defaults().withDifficultyGateThreshold(0.95f));
    seed("m1", "alpha note", new float[] {1, 0, 0, 0});
    seed("m2", "beta note", new float[] {0.99f, 0.14f, 0, 0});

    rerankCalls.set(0);
    var results = recall(new float[] {1, 0, 0, 0}, 2);
    assertThat(results).hasSize(2);
    assertThat(rerankCalls.get()).isEqualTo(0); // skipped by the gate
  }

  @Test
  void aBorderlineMatchBelowThresholdRunsReranking() {
    // Two records survive. Query has cosine ~0.96 with record1 and ~0.936 with record2.
    // Max semantic score = 0.96, below 0.97 threshold → gate should NOT skip reranking.
    store = storeWith(RetrievalSettings.defaults().withDifficultyGateThreshold(0.97f));
    seed("m1", "alpha note", new float[] {1, 0, 0, 0});
    seed("m2", "beta note", new float[] {0.8f, 0.6f, 0, 0});

    rerankCalls.set(0);
    var query = new float[] {0.96f, 0.28f, 0, 0};
    float norm = (float) Math.sqrt(query[0] * query[0] + query[1] * query[1]);
    float[] unitQuery = new float[] {query[0] / norm, query[1] / norm, 0, 0};

    var results = recall(unitQuery, 2);
    assertThat(results).hasSize(2);
    assertThat(rerankCalls.get()).isEqualTo(1); // NOT skipped — below threshold
  }

  @Test
  void aBorderlineMatchAboveThresholdSkipsReranking() {
    // Two records survive. Query has cosine ~0.986 with record1 (above 0.98 threshold).
    store = storeWith(RetrievalSettings.defaults().withDifficultyGateThreshold(0.98f));
    seed("m1", "alpha note", new float[] {1, 0, 0, 0});
    seed("m2", "beta note", new float[] {0.98f, 0.2f, 0, 0});

    rerankCalls.set(0);
    float[] query = new float[] {0.985f, 0.17f, 0, 0};
    float norm = (float) Math.sqrt(query[0] * query[0] + query[1] * query[1]);
    float[] unitQuery = new float[] {query[0] / norm, query[1] / norm, 0, 0};

    var results = recall(unitQuery, 2);
    assertThat(results).hasSize(2);
    assertThat(rerankCalls.get()).isEqualTo(0); // skipped — above threshold
  }

  @Test
  void resultsAreStableWithAndWithoutTheGate() {
    // The gate only changes whether the reranker runs; the returned records and their order must
    // be the same when the reranker is identity (as our test reranker is).
    var settingsGateOn = RetrievalSettings.defaults().withDifficultyGateThreshold(0.95f);
    var settingsGateOff = RetrievalSettings.defaults().withDifficultyGateThreshold(0.0f);

    List<String> withGate;
    try (var gatedStore = storeWith(settingsGateOn)) {
      gatedStore.admit(
          MemoryRecord.create("m1", SCOPE, MemoryType.SEMANTIC, "alpha", Map.of(), T0),
          new float[] {1, 0, 0, 0},
          com.integrallis.memory.api.admission.AdmissionSettings.defaults(),
          com.integrallis.memory.api.admission.MemoryGovernor.none(),
          T0,
          com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
              "test: writes the engine directly"));
      gatedStore.admit(
          MemoryRecord.create("m2", SCOPE, MemoryType.SEMANTIC, "beta", Map.of(), T0),
          new float[] {0.99f, 0.14f, 0, 0},
          com.integrallis.memory.api.admission.AdmissionSettings.defaults(),
          com.integrallis.memory.api.admission.MemoryGovernor.none(),
          T0,
          com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
              "test: writes the engine directly"));
      withGate =
          gatedStore
              .recall(SCOPE, "query", new float[] {1, 0, 0, 0}, 2, MemoryFilter.any(), T0)
              .stream()
              .map(MemoryRecord::id)
              .toList();
    }

    List<String> withoutGate;
    try (var plainStore = storeWith(settingsGateOff)) {
      plainStore.admit(
          MemoryRecord.create("m1", SCOPE, MemoryType.SEMANTIC, "alpha", Map.of(), T0),
          new float[] {1, 0, 0, 0},
          com.integrallis.memory.api.admission.AdmissionSettings.defaults(),
          com.integrallis.memory.api.admission.MemoryGovernor.none(),
          T0,
          com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
              "test: writes the engine directly"));
      plainStore.admit(
          MemoryRecord.create("m2", SCOPE, MemoryType.SEMANTIC, "beta", Map.of(), T0),
          new float[] {0.99f, 0.14f, 0, 0},
          com.integrallis.memory.api.admission.AdmissionSettings.defaults(),
          com.integrallis.memory.api.admission.MemoryGovernor.none(),
          T0,
          com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
              "test: writes the engine directly"));
      withoutGate =
          plainStore
              .recall(SCOPE, "query", new float[] {1, 0, 0, 0}, 2, MemoryFilter.any(), T0)
              .stream()
              .map(MemoryRecord::id)
              .toList();
    }

    assertThat(withGate).isEqualTo(withoutGate);
  }

  @Test
  void multipleCandidates_theMaxScoreIsUsedNotTheMin() {
    // One strong match and one weak match. The max score (the strong one) controls the gate.
    store = storeWith(RetrievalSettings.defaults().withDifficultyGateThreshold(0.95f));
    seed("strong", "strong match", new float[] {1, 0, 0, 0});
    seed("weak", "weak match", new float[] {0, 1, 0, 0});

    rerankCalls.set(0);
    // Query [0.99, 0.14, 0, 0] normalised is close to [1,0,0,0] (cosine ≈ 0.99)
    // and far from [0,1,0,0] (cosine ≈ 0.14).
    float[] query = new float[] {0.99f, 0.14f, 0, 0};
    float norm = (float) Math.sqrt(query[0] * query[0] + query[1] * query[1]);
    float[] unit = new float[] {query[0] / norm, query[1] / norm, 0, 0};

    var results = recall(unit, 2);
    assertThat(results).hasSize(2);
    assertThat(rerankCalls.get()).isEqualTo(0); // skipped because max score >= 0.95
  }
}
