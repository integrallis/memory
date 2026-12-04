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
package com.integrallis.memory.store.vectors;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.api.temporal.InvalidationClaim;
import com.integrallis.memory.api.temporal.InvalidationReason;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * #293 third review pass: records closed before the instant asked about are the nearest neighbours,
 * and recall on the vectors index must still return k records that held, as the brute-force index
 * does. Two shapes: with a known-time (the pushdown cannot bound validTo, so the closed records
 * reach the index's top k), and without one (closed records the index pads past are filtered after
 * the cut).
 */
class ClosedNeighboursDoNotUnderfetchTest {

  private static final MemoryScope USER = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant T1 = Instant.parse("2026-03-02T00:00:00Z");
  private static final Instant T5 = Instant.parse("2026-03-10T00:00:00Z");
  private static final Instant NOW = Instant.parse("2026-03-20T00:00:00Z");
  private static final float[] QUERY = {1, 0, 0, 0};

  /** Three retracted near neighbours of the query, six valid ones further away. */
  private static MemoryStore seeded(Supplier<MemoryStore> open) {
    var store = open.get();
    var settings = AdmissionSettings.defaults().withoutSemanticDedup();
    for (int i = 0; i < 3; i++) {
      var id = "X" + i;
      store.admit(
          MemoryRecord.create(
              id,
              USER,
              MemoryType.SEMANTIC,
              "closed early " + i,
              Map.of(WriteAuthority.KEY, "HUMAN"),
              T0),
          new float[] {1f, 0.01f * (i + 1), 0, 0},
          settings,
          d -> {},
          T0,
          MemoryStore.CandidateAccess.system("test"));
      store.invalidate(
          USER, id, InvalidationClaim.of(T1, InvalidationReason.RETRACTED, "jordan", T1));
    }
    for (int i = 0; i < 6; i++) {
      store.admit(
          MemoryRecord.create(
              "V" + i,
              USER,
              MemoryType.SEMANTIC,
              "valid " + i,
              Map.of(WriteAuthority.KEY, "HUMAN"),
              T0),
          new float[] {0.9f - 0.05f * i, 0.4f + 0.05f * i, 0.1f * i, 0},
          settings,
          d -> {},
          T0,
          MemoryStore.CandidateAccess.system("test"));
    }
    return store;
  }

  private static MemoryStore brute() {
    return new MemoryStore(
        new InMemoryDocumentStore(),
        new BruteForceVectorIndex(4),
        null,
        RetrievalSettings.defaults().semanticOnly());
  }

  private static MemoryStore vectors() {
    return new MemoryStore(
        new InMemoryDocumentStore(),
        VectorCollectionIndex.inMemory(4),
        null,
        RetrievalSettings.defaults().semanticOnly());
  }

  private static List<String> recall(MemoryStore store, int k, MemoryFilter filter) {
    return store.recall(USER, QUERY, k, filter, NOW).stream().map(MemoryRecord::id).toList();
  }

  @ParameterizedTest(name = "k={0}")
  @ValueSource(ints = {1, 3, 5})
  void withAKnownTimeTheVectorsIndexReturnsWhatTheBruteForceIndexDoes(int k) {
    var filter = MemoryFilter.any().validAt(T5).knownAt(NOW);
    try (var brute = seeded(ClosedNeighboursDoNotUnderfetchTest::brute);
        var vectors = seeded(ClosedNeighboursDoNotUnderfetchTest::vectors)) {
      var expected = recall(brute, k, filter);
      assertThat(expected).hasSize(k);
      assertThat(recall(vectors, k, filter)).isEqualTo(expected);
    }
  }

  @ParameterizedTest(name = "k={0}")
  @ValueSource(ints = {1, 2, 3})
  void withoutAKnownTimeClosedNeighboursDoNotTakeTheSlots(int k) {
    var filter = MemoryFilter.any();
    try (var brute = seeded(ClosedNeighboursDoNotUnderfetchTest::brute);
        var vectors = seeded(ClosedNeighboursDoNotUnderfetchTest::vectors)) {
      var expected = recall(brute, k, filter);
      assertThat(expected).hasSize(k);
      assertThat(recall(vectors, k, filter)).isEqualTo(expected);
    }
  }

  /** Three retracted near neighbours and a single valid record further away. */
  private static MemoryStore seededSparse(Supplier<MemoryStore> open) {
    var store = open.get();
    var settings = AdmissionSettings.defaults().withoutSemanticDedup();
    float[][] near = {{1f, 0.01f, 0, 0}, {1f, 0.02f, 0, 0}, {1f, 0.03f, 0, 0}};
    for (int i = 0; i < near.length; i++) {
      var id = "X" + i;
      store.admit(
          MemoryRecord.create(
              id,
              USER,
              MemoryType.SEMANTIC,
              "closed early " + i,
              Map.of(WriteAuthority.KEY, "HUMAN"),
              T0),
          near[i],
          settings,
          d -> {},
          T0,
          MemoryStore.CandidateAccess.system("test"));
      store.invalidate(
          USER, id, InvalidationClaim.of(T1, InvalidationReason.RETRACTED, "jordan", T1));
    }
    store.admit(
        MemoryRecord.create(
            "V", USER, MemoryType.SEMANTIC, "valid one", Map.of(WriteAuthority.KEY, "HUMAN"), T0),
        new float[] {0.6f, 0.8f, 0, 0},
        settings,
        d -> {},
        T0,
        MemoryStore.CandidateAccess.system("test"));
    return store;
  }

  /**
   * The reviewer's no-known-time shape: closed neighbours padded past and filtered after the cut.
   */
  @ParameterizedTest(name = "k={0}")
  @ValueSource(ints = {1, 2})
  void aSingleValidRecordBehindClosedNeighboursIsStillRecalled(int k) {
    for (var filter : List.of(MemoryFilter.any(), MemoryFilter.any().validAt(T5))) {
      try (var vectors = seededSparse(ClosedNeighboursDoNotUnderfetchTest::vectors)) {
        assertThat(recall(vectors, k, filter)).as(filter.toString()).containsExactly("V");
      }
    }
  }
}
