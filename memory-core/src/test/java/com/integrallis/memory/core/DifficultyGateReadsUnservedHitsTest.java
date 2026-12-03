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
import com.integrallis.memory.api.inference.Reranker;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.api.review.ReviewItem;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * PR #451 review: the difficulty gate (memory.server.rerank.difficulty-gate) reads
 * rankings.getFirst() -- the raw index hits -- before hydrateAndTouch drops records recall never
 * serves. A record held for review ("review"="pending") is in the vector index and passes the index
 * filter, so a near-verbatim pending record trips the gate and the reranker is skipped for a result
 * list whose best served cosine is far below the threshold.
 */
class DifficultyGateReadsUnservedHitsTest {

  static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  static final Instant T1 = Instant.parse("2026-04-01T00:00:00Z");
  static final Instant T2 = Instant.parse("2026-04-02T00:00:00Z");

  @Test
  void aPendingReviewRecordDoesNotTripTheGate() {
    var calls = new AtomicInteger();
    Reranker counting =
        (query, docs) -> {
          calls.incrementAndGet();
          return java.util.stream.IntStream.range(0, docs.size()).boxed().toList();
        };
    try (var store =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(3),
            null,
            RetrievalSettings.defaults().semanticOnly().withDifficultyGateThreshold(0.9f),
            counting,
            3)) {
      store.reviewQueue(true);
      // Same conflict ReviewQueueTest uses: authoritative incumbent, untrusted challenger -> held.
      claim(store, "old", "Jordan works at Acme.", "authoritative", T0, 1, 0, 0);
      claim(store, "new", "Jordan works at Globex.", "untrusted", T1, 0, 1, 0);
      assertThat(store.reviewItems(SCOPE, ReviewItem.Status.OPEN)).hasSize(1);
      // Two ordinary memories the query only half matches (cosine 0.6 and 0.5).
      plain(store, "x", "Globex has an office in Leeds.", 0, 0.6f, 0.8f);
      plain(store, "y", "Globex was founded in 1999.", 0, 0.5f, 0.866f);

      // Query aims straight at the pending record (cosine 1.0).
      var served =
          store.recall(
              SCOPE,
              "where does Jordan work",
              new float[] {0, 1, 0},
              2,
              MemoryFilter.any(),
              T2,
              false);

      assertThat(served).extracting(MemoryRecord::id).containsExactlyInAnyOrder("x", "y");
      // Best served cosine is 0.6 < 0.9, so the reranker must run. Fails: calls == 0 and
      // rerankSkippedByGate == 1, decided by a record the caller never sees.
      assertThat(store.rerankSkippedByGate()).as("skipped by gate").isZero();
      assertThat(calls).hasValue(1);
    }
  }

  private static void claim(
      MemoryStore store, String id, String content, String trust, Instant at, float... v) {
    var meta = new HashMap<String, String>(Map.of("subject", "jordan", "predicate", "employer"));
    meta.put("authority", "AGENT");
    meta.put("trust", trust);
    store.admit(
        MemoryRecord.create(id, SCOPE, MemoryType.SEMANTIC, content, meta, at),
        v,
        AdmissionSettings.defaults(),
        d -> {},
        at,
        MemoryStore.CandidateAccess.system("test: writes the engine directly"));
  }

  private static void plain(MemoryStore store, String id, String content, float... v) {
    store.admit(
        MemoryRecord.create(
            id, SCOPE, MemoryType.SEMANTIC, content, Map.of("authority", "AGENT"), T0),
        v,
        AdmissionSettings.defaults(),
        d -> {},
        T0,
        MemoryStore.CandidateAccess.system("test: writes the engine directly"));
  }
}
