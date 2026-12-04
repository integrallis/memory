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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * #494: most records are closed and sit nearer the query than any record that still holds, the
 * shape a store takes once older versions pile up. The reviewer's probe (20,000 records, 90% closed
 * early, dimension 32) found that on main default recall ({@code MemoryFilter.any()}, which the
 * store pins to "valid now") and a valid-time-only recall returned nothing on the vectors index
 * while the brute-force index returned k: one engine search, then the short filtered answer was
 * read as "no more results" because it and the tombstones added up to less than was fetched.
 *
 * <p>Each recall must equal the brute-force index's, at k = 1, 10 and 50, for every filter shape,
 * and must stay within a fixed number of engine searches.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class CrowdedClosedRecordsTest {

  private static final MemoryScope USER = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant T1 = Instant.parse("2026-03-02T00:00:00Z");
  private static final Instant T5 = Instant.parse("2026-03-10T00:00:00Z");
  private static final Instant NOW = Instant.parse("2026-03-20T00:00:00Z");
  private static final int DIMENSION = 32;
  private static final int RECORDS = 20_000;

  /**
   * Engine searches one recall may make here. The rule widens by doubling the fetch and switches to
   * an exact scan of the candidates once the next pass would read half the collection, so with the
   * first fetch already above the tombstone count this scenario needs one search; two leaves room
   * for a single widening without admitting a walk over the collection.
   */
  private static final long MAX_ENGINE_SEARCHES = 2;

  private VectorCollectionIndex index;
  private MemoryStore vectors;
  private MemoryStore brute;

  @BeforeAll
  void seed() {
    index = VectorCollectionIndex.inMemory(DIMENSION);
    vectors =
        new MemoryStore(
            new InMemoryDocumentStore(), index, null, RetrievalSettings.defaults().semanticOnly());
    brute =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(DIMENSION),
            null,
            RetrievalSettings.defaults().semanticOnly());
    var random = new Random(7);
    var settings = AdmissionSettings.defaults().withoutSemanticDedup().withoutExactDedup();
    for (var i = 0; i < RECORDS; i++) {
      var v = new float[DIMENSION];
      for (var d = 0; d < DIMENSION; d++) {
        v[d] = (float) random.nextGaussian();
      }
      var closed = i % 10 != 0;
      if (closed) {
        v[0] += 6; // the closed records crowd the query direction
      }
      var record =
          MemoryRecord.create(
              "r" + i,
              USER,
              MemoryType.SEMANTIC,
              "text " + i,
              Map.of(WriteAuthority.KEY, "HUMAN"),
              T0);
      for (var store : List.of(vectors, brute)) {
        store.admit(record, v, settings, d -> {}, T0, MemoryStore.CandidateAccess.system("test"));
        if (closed) {
          store.invalidate(
              USER,
              record.id(),
              InvalidationClaim.of(T1, InvalidationReason.RETRACTED, "jordan", T1));
        }
      }
    }
  }

  @AfterAll
  void close() {
    vectors.close();
    brute.close();
  }

  Stream<Arguments> cases() {
    var out = new ArrayList<Arguments>();
    for (var k : new int[] {1, 10, 50}) {
      out.add(Arguments.of("any()", MemoryFilter.any(), k));
      out.add(Arguments.of("validAt", MemoryFilter.any().validAt(T5), k));
      out.add(Arguments.of("validAt+knownAt", MemoryFilter.any().validAt(T5).knownAt(NOW), k));
    }
    return out.stream();
  }

  @ParameterizedTest(name = "{0} k={2}")
  @MethodSource("cases")
  void theVectorsIndexRecallsWhatTheBruteForceIndexDoesWithinABoundedNumberOfSearches(
      String name, MemoryFilter filter, int k) {
    var query = new float[DIMENSION];
    query[0] = 1;
    var expected = ids(brute.recall(USER, query, k, filter, NOW));
    assertThat(expected).as("brute force, %s k=%d", name, k).hasSize(k);

    index.resetSearchWork();
    var actual = ids(vectors.recall(USER, query, k, filter, NOW));

    assertThat(actual).as("vectors index, %s k=%d", name, k).isEqualTo(expected);
    assertThat(index.engineSearches())
        .as("engine searches for one recall, %s k=%d", name, k)
        .isLessThanOrEqualTo(MAX_ENGINE_SEARCHES);
    assertThat(index.recordsScanned())
        .as("records the exact scan read, %s k=%d", name, k)
        .isLessThanOrEqualTo(RECORDS);
  }

  private static List<String> ids(List<MemoryRecord> records) {
    return records.stream().map(MemoryRecord::id).toList();
  }
}
