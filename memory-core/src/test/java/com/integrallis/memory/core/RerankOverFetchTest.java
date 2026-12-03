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
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * A rerank over-fetch of {@code n} hands the reranker {@code n·k} candidates where that many exist
 * (class 2, a count set on one stage and capped by another). The retrievers fetched {@code
 * overFetch·k} (4k by default) whatever the reranker asked for, so any rerank over-fetch above 4
 * was silently 4 while the boot log and {@code /config} reported the configured value.
 */
class RerankOverFetchTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");

  private MemoryStore store;

  @AfterEach
  void tearDown() {
    if (store != null) {
      store.close();
    }
  }

  private int candidatesSeen(RetrievalSettings settings, int rerankOverFetch, int k) {
    var seen = new AtomicInteger();
    Reranker recording =
        (query, documents) -> {
          seen.set(documents.size());
          return IntStream.range(0, documents.size()).boxed().toList();
        };
    store =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(2),
            new Bm25TextIndex(),
            settings,
            recording,
            rerankOverFetch);
    for (var i = 0; i < 100; i++) {
      // Distinct directions, so none is an exact or near duplicate of another at admission.
      var angle = Math.toRadians(i * 0.5);
      store.admit(
          MemoryRecord.create(
              "m" + i, SCOPE, MemoryType.SEMANTIC, "keyword memory " + i, Map.of(), T0),
          new float[] {(float) Math.cos(angle), (float) Math.sin(angle)},
          AdmissionSettings.defaults().withoutSemanticDedup(),
          MemoryGovernor.none(),
          T0,
          com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
              "test: writes the engine directly"));
    }
    store.recall(SCOPE, "keyword", new float[] {1, 0}, k, MemoryFilter.any(), T0, false);
    return seen.get();
  }

  @Test
  void semanticRecallHandsTheRerankerTheConfiguredOverFetch() {
    assertThat(candidatesSeen(RetrievalSettings.defaults().semanticOnly(), 10, 2)).isEqualTo(20);
  }

  @Test
  void hybridRecallHandsTheRerankerTheConfiguredOverFetch() {
    assertThat(candidatesSeen(RetrievalSettings.defaults().hybrid(), 10, 2)).isEqualTo(20);
  }

  @Test
  void anOverFetchWithinTheRetrieversBudgetIsUnchanged() {
    assertThat(candidatesSeen(RetrievalSettings.defaults().semanticOnly(), 3, 2)).isEqualTo(6);
  }
}
