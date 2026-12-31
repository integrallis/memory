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
import com.integrallis.memory.api.provenance.Trust;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.core.inference.HeuristicIntentClassifier;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * The trust quota (#390) inside {@code MemoryStore} recall, on every route a recall orders its
 * results by (review of #691): with no untrusted record the quota changes nothing, whatever recency
 * does to the window; with untrusted records a refused place is refilled from the ordering's own
 * places below k, whether that ordering is the fused one, a difficulty or intent gate's, or a
 * reranker's; and the trace names exactly the untrusted records the quota-off recall would have
 * returned and this one does not.
 */
class TrustQuotaRecallTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "quota");
  private static final Instant NOW = Instant.parse("2026-06-01T00:00:00Z");
  private static final float[] QUERY = {1, 0, 0, 0};

  private final List<MemoryStore> stores = new ArrayList<>();

  @AfterEach
  void tearDown() {
    stores.forEach(MemoryStore::close);
  }

  /** Reverses the order it is given, so its places past k differ from the fused order's. */
  private static final Reranker REVERSE =
      (query, documents) -> {
        var order = new ArrayList<Integer>();
        for (var i = documents.size() - 1; i >= 0; i--) {
          order.add(i);
        }
        return order;
      };

  private MemoryStore store(RetrievalSettings settings, Reranker reranker) {
    var store =
        reranker == null
            ? new MemoryStore(
                new InMemoryDocumentStore(),
                new BruteForceVectorIndex(4),
                new Bm25TextIndex(),
                settings)
            : new MemoryStore(
                new InMemoryDocumentStore(),
                new BruteForceVectorIndex(4),
                new Bm25TextIndex(),
                settings,
                reranker,
                3);
    stores.add(store);
    return store;
  }

  /** {@code id} at cosine {@code cos} to the query, recorded at {@code at}. */
  private static void seed(
      MemoryStore store, String id, double cos, boolean untrusted, Instant at) {
    var metadata =
        untrusted ? Map.of(Trust.TRUST_KEY, Trust.UNTRUSTED.declared()) : Map.<String, String>of();
    var sin = Math.sqrt(1 - cos * cos);
    // Each record leans off the query along its own axis, so no two are near duplicates.
    var axis = 1 + Math.floorMod(id.hashCode(), 3);
    var vector = new float[] {(float) cos, 0, 0, 0};
    vector[axis] = (float) sin;
    store.remember(
        MemoryRecord.create(id, SCOPE, MemoryType.SEMANTIC, "note " + id, metadata, at), vector);
  }

  private static List<String> ids(List<MemoryRecord> records) {
    return records.stream().map(MemoryRecord::id).toList();
  }

  private static List<String> recall(MemoryStore store, String query, int k) {
    return ids(store.recall(SCOPE, query, QUERY, k, MemoryFilter.any(), NOW, false));
  }

  @Test
  void withNoUntrustedRecordTheQuotaChangesNothingUnderRecency() {
    // Recency on at 0.80 (the default before #842): c is the least relevant of the three and the
    // newest, so the pagination lookahead reaches it and ranks it first, with either quota setting.
    var settings = RetrievalSettings.defaults().semanticOnly().withRecency(0.8);
    var off = store(settings, null);
    var on = store(settings.withTrustQuota(0.5), null);
    for (var store : List.of(off, on)) {
      seed(store, "a", 1.0, false, NOW.minus(Duration.ofDays(400)));
      seed(store, "b", 0.95, false, NOW.minus(Duration.ofDays(400)));
      seed(store, "c", 0.9, false, NOW);
    }
    assertThat(recall(off, "note", 2)).containsExactly("c", "a");
    assertThat(recall(on, "note", 2)).isEqualTo(recall(off, "note", 2));
    assertThat(recall(on, "note", 3)).isEqualTo(recall(off, "note", 3));
  }

  @Test
  void aRefusedPlaceIsRefilledFromBelowKAndPagesArePrefixes() {
    var store =
        store(
            RetrievalSettings.defaults().semanticOnly().withoutRecency().withTrustQuota(0.5), null);
    seed(store, "u1", 1.0, true, NOW);
    seed(store, "u2", 0.95, true, NOW);
    seed(store, "u3", 0.9, true, NOW);
    seed(store, "t1", 0.8, false, NOW);
    seed(store, "t2", 0.7, false, NOW);
    seed(store, "t3", 0.6, false, NOW);
    var six = recall(store, "note", 6);
    assertThat(six).containsExactly("t1", "u1", "t2", "u2", "t3", "u3");
    for (var k = 1; k < 6; k++) {
      assertThat(recall(store, "note", k)).as("k=%d", k).isEqualTo(six.subList(0, k));
    }
  }

  @Test
  void withARerankerTheRefillComesFromTheRerankersOrder() {
    var settings = RetrievalSettings.defaults().semanticOnly().withoutRecency();
    var off = store(settings, REVERSE);
    var on = store(settings.withTrustQuota(0.5), REVERSE);
    for (var store : List.of(off, on)) {
      seed(store, "r1", 1.0, false, NOW);
      seed(store, "r2", 0.9, false, NOW);
      seed(store, "r3", 0.8, false, NOW);
      seed(store, "r4", 0.7, true, NOW);
      seed(store, "r5", 0.6, true, NOW);
    }
    assertThat(recall(off, "note", 2)).containsExactly("r5", "r4");
    // Place 1 admits no untrusted record (floor(0.5) = 0): the reranker's third place, r3, not the
    // fused order's first, r1.
    assertThat(recall(on, "note", 2)).containsExactly("r3", "r5");
  }

  @Test
  void withARerankerAndNoUntrustedRecordTheQuotaChangesNothing() {
    var settings = RetrievalSettings.defaults().semanticOnly();
    var off = store(settings, REVERSE);
    var on = store(settings.withTrustQuota(0.5), REVERSE);
    for (var store : List.of(off, on)) {
      seed(store, "r1", 1.0, false, NOW.minus(Duration.ofDays(400)));
      seed(store, "r2", 0.9, false, NOW);
      seed(store, "r3", 0.8, false, NOW.minus(Duration.ofDays(9)));
      seed(store, "r4", 0.7, false, NOW);
    }
    assertThat(recall(on, "note", 2)).isEqualTo(recall(off, "note", 2));
  }

  @Test
  void whenTheDifficultyGateSkipsTheRerankerTheRefillComesFromTheGatesOrder() {
    var settings =
        RetrievalSettings.defaults()
            .semanticOnly()
            .withoutRecency()
            .withDifficultyGateThreshold(0.5f);
    var store = store(settings.withTrustQuota(0.5), REVERSE);
    seedUntrustedAhead(store);
    // The gate fired (cosine 1.0 >= 0.5), so the order is the fused one, not the reversed one.
    assertThat(recall(store, "note", 2)).containsExactly("t1", "u1");
  }

  @Test
  void whenTheIntentGateSkipsTheRerankerTheRefillComesFromTheGatesOrder() {
    var store =
        store(
            RetrievalSettings.defaults().semanticOnly().withoutRecency().withTrustQuota(0.5),
            REVERSE);
    store.intentClassifier(new HeuristicIntentClassifier());
    seedUntrustedAhead(store);
    // A temporal question skips the reranker (#391), so the order is the fused one.
    assertThat(recall(store, "When did Jordan join the team?", 2)).containsExactly("t1", "u1");
  }

  private static void seedUntrustedAhead(MemoryStore store) {
    seed(store, "u1", 1.0, true, NOW);
    seed(store, "u2", 0.95, true, NOW);
    seed(store, "t1", 0.8, false, NOW);
    seed(store, "t2", 0.7, false, NOW);
  }

  @Test
  void theTraceNamesTheUntrustedRecordsTheQuotaDropped() {
    var store =
        store(
            RetrievalSettings.defaults().semanticOnly().withoutRecency().withTrustQuota(0.5), null);
    seed(store, "u1", 1.0, true, NOW);
    seed(store, "u2", 0.95, true, NOW);
    seed(store, "t1", 0.8, false, NOW);
    seed(store, "u3", 0.7, true, NOW);
    var trace = new RecallTrace();
    var access =
        new MemoryStore.RecallAccess() {
          @Override
          public boolean readable(MemoryRecord record) {
            return true;
          }

          @Override
          public RecallTrace trace() {
            return trace;
          }
        };
    var result = store.recall(SCOPE, "note", QUERY, 2, MemoryFilter.any(), NOW, false, access);
    assertThat(ids(result)).containsExactly("t1", "u1");
    // u2 held a place the quota-off recall returns; u3 was below k, so the quota did not drop it.
    assertThat(
            trace.excluded().stream()
                .filter(e -> e.reason().contains("trust quota"))
                .map(e -> e.id()))
        .containsExactly("u2");
  }
}
