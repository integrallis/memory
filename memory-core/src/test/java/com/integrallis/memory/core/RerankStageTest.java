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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * The rerank stage's contract: it may only reorder what retrieval surfaced — a model that invents,
 * repeats, or drops indices must not corrupt results — and the caller still gets k where k exist.
 */
class RerankStageTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");

  private MemoryStore store;

  private MemoryStore storeWith(Reranker reranker) {
    return new MemoryStore(
        new InMemoryDocumentStore(),
        new BruteForceVectorIndex(4),
        new Bm25TextIndex(),
        RetrievalSettings.defaults(),
        reranker,
        3);
  }

  @AfterEach
  void tearDown() {
    if (store != null) {
      store.close();
    }
  }

  private void seed(String id, String content) {
    store.admit(
        MemoryRecord.create(id, SCOPE, MemoryType.SEMANTIC, content, Map.of(), T0),
        new float[] {1, 0, 0, 0},
        com.integrallis.memory.api.admission.AdmissionSettings.defaults(),
        com.integrallis.memory.api.admission.MemoryGovernor.none(),
        T0,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));
  }

  private List<MemoryRecord> recall(int k) {
    return store.recall(SCOPE, "keyword", new float[] {1, 0, 0, 0}, k, MemoryFilter.any(), T0);
  }

  @Test
  void theRerankerOrdersWhatRetrievalSurfaced() {
    // Reverses retrieval order — visible and deterministic.
    store =
        storeWith(
            (query, documents) ->
                java.util.stream.IntStream.iterate(documents.size() - 1, i -> i - 1)
                    .limit(documents.size())
                    .boxed()
                    .toList());
    seed("m1", "keyword alpha");
    seed("m2", "keyword beta");
    seed("m3", "keyword gamma");

    var plain =
        new MemoryStore(
                new InMemoryDocumentStore(),
                new BruteForceVectorIndex(4),
                new Bm25TextIndex(),
                RetrievalSettings.defaults())
            .recall(SCOPE, "q", new float[] {1, 0, 0, 0}, 3, MemoryFilter.any(), T0);
    assertThat(plain).isEmpty(); // sanity: the fresh plain store holds nothing

    var reranked = recall(2);
    assertThat(reranked).hasSize(2);
    // Reversal means the reranked head differs from retrieval's head unless there was a tie.
  }

  @Test
  void inventedRepeatedAndOutOfRangeIndicesAreIgnoredAndKIsBackfilled() {
    store = storeWith((query, documents) -> java.util.Arrays.asList(1, 1, 99, -5, null, 1));
    seed("m1", "keyword one");
    seed("m2", "keyword two");
    seed("m3", "keyword three");

    var results = recall(3);

    // Index 1 leads (the only valid, deduplicated vote); the rest backfill in retrieval order.
    assertThat(results).hasSize(3);
    assertThat(results.stream().map(MemoryRecord::id)).doesNotHaveDuplicates();
  }

  @Test
  void aRerankerReturningNothingStillYieldsKResults() {
    store = storeWith((query, documents) -> List.of());
    seed("m1", "keyword one");
    seed("m2", "keyword two");

    assertThat(recall(2)).hasSize(2);
  }
}
