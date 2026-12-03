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

import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.MemoryGovernor;
import com.integrallis.memory.api.inference.Reranker;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.core.inference.HeuristicIntentClassifier;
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
 * #391: Intent-routed recall. TEMPORAL and CONTRADICTION intents skip the reranker. The test
 * observes whether the reranker ran. (The gate never changes expansion depth; that is pinned
 * through the server in RetrievalKnobsHttpTest.)
 */
class IntentRoutedRecallTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");

  private final AtomicInteger rerankCalls = new AtomicInteger(0);
  private MemoryStore store;

  @AfterEach
  void tearDown() {
    if (store != null) {
      store.close();
    }
  }

  private MemoryStore storeWith(RetrievalSettings settings) {
    var recordingReranker =
        new Reranker() {
          @Override
          public List<Integer> rerank(String query, List<String> documents) {
            rerankCalls.incrementAndGet();
            return java.util.stream.IntStream.range(0, documents.size()).boxed().toList();
          }
        };
    return new MemoryStore(
        new InMemoryDocumentStore(),
        new BruteForceVectorIndex(4),
        new Bm25TextIndex(),
        settings,
        recordingReranker,
        3);
  }

  @Test
  void temporalQuery_withIntentGate_skipsRerank() {
    // When the intent classifier is installed, a TEMPORAL query bypasses the reranker.
    var settings = RetrievalSettings.defaults().withDifficultyGateThreshold(0.0f);
    store = storeWith(settings);
    store.intentClassifier(new HeuristicIntentClassifier());

    seed("m1", "Jordan joined in March.", new float[] {1.0f, 0.0f, 0.0f, 0.0f});
    seed("m2", "Jordan prefers email.", new float[] {0.0f, 1.0f, 0.0f, 0.0f});

    rerankCalls.set(0);
    store.recall(
        SCOPE,
        "When did Jordan join?",
        new float[] {1.0f, 0.0f, 0.0f, 0.0f},
        2,
        MemoryFilter.any(),
        T0);

    // The query "When did Jordan join?" is classified as TEMPORAL, which skips rerank.
    assertThat(rerankCalls.get()).isZero();
  }

  @Test
  void generalQuery_withIntentGate_stillReranks() {
    // A GENERAL query with the intent gate installed still runs the reranker.
    var settings = RetrievalSettings.defaults().withDifficultyGateThreshold(0.0f);
    store = storeWith(settings);
    store.intentClassifier(new HeuristicIntentClassifier());

    seed("m1", "Jordan joined in March.", new float[] {1.0f, 0.0f, 0.0f, 0.0f});
    seed("m2", "Jordan prefers email.", new float[] {0.0f, 1.0f, 0.0f, 0.0f});

    rerankCalls.set(0);
    store.recall(
        SCOPE,
        "Tell me about Jordan.",
        new float[] {1.0f, 0.0f, 0.0f, 0.0f},
        2,
        MemoryFilter.any(),
        T0);

    // GENERAL intent does not skip rerank.
    assertThat(rerankCalls.get()).isGreaterThanOrEqualTo(1);
  }

  @Test
  void noIntentGate_everythingReranksAsNormal() {
    // Without an intent classifier, the store behaves exactly as before.
    var settings = RetrievalSettings.defaults().withDifficultyGateThreshold(0.0f);
    store = storeWith(settings);
    // No intentClassifier installed.

    seed("m1", "Jordan joined in March.", new float[] {1.0f, 0.0f, 0.0f, 0.0f});
    seed("m2", "Jordan prefers email.", new float[] {0.0f, 1.0f, 0.0f, 0.0f});

    rerankCalls.set(0);
    store.recall(
        SCOPE,
        "When did Jordan join?",
        new float[] {1.0f, 0.0f, 0.0f, 0.0f},
        2,
        MemoryFilter.any(),
        T0);

    assertThat(rerankCalls.get()).isGreaterThanOrEqualTo(1);
  }

  private void seed(String id, String content, float[] embedding) {
    store.admit(
        MemoryRecord.create(id, SCOPE, MemoryType.SEMANTIC, content, Map.of(), T0),
        embedding,
        AdmissionSettings.defaults(),
        MemoryGovernor.none(),
        T0,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));
  }
}
