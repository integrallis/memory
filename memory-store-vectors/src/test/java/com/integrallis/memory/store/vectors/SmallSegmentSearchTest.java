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

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A small tenant in a large shared collection (#478, review of #487). Main answered a filtered
 * search whose filter matched few records with whatever the engine's post-filter pool happened to
 * hold, often nothing: measured in the review on a 60k collection, a 6-record segment got 0 of 6.
 * The first fix widened the pool to the whole collection, which was exact but cost a pass over
 * every tenant's records (102.7 ms at 60k against 4.8 ms for brute force). A selective filter now
 * scans the records it can match, exactly, without an engine search.
 */
class SmallSegmentSearchTest {

  static final int DIMENSION = 16;
  static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");

  private static float[] random(Random random) {
    var v = new float[DIMENSION];
    for (var i = 0; i < DIMENSION; i++) {
      v[i] = (float) random.nextGaussian();
    }
    return v;
  }

  private static MemoryRecord record(MemoryScope scope, String id) {
    return MemoryRecord.create(id, scope, MemoryType.SEMANTIC, "text " + id, Map.of(), T0);
  }

  @Test
  void aSixRecordSegmentInALargeCollectionIsScannedExactlyWithoutAnEngineSearch() {
    var random = new Random(478);
    var big = MemoryScope.of("acme", "big");
    var small = MemoryScope.of("acme", "small");
    try (var index = VectorCollectionIndex.inMemory(DIMENSION);
        var exact = new BruteForceVectorIndex(DIMENSION)) {
      for (var i = 0; i < 20_000; i++) {
        var v = random(random);
        index.upsert(record(big, "b" + i), v);
        exact.upsert(record(big, "b" + i), v);
      }
      for (var i = 0; i < 6; i++) {
        var v = random(random);
        index.upsert(record(small, "s" + i), v);
        exact.upsert(record(small, "s" + i), v);
      }
      index.commit();
      var query = random(random);
      var filter = MemoryFilter.any().inScope(small).validAt(T0.plusSeconds(1));
      index.resetSearchWork();

      var found = index.search(query, 40, filter);

      assertThat(found).isEqualTo(exact.search(query, 40, filter));
      assertThat(found).hasSize(6);
      assertThat(index.engineSearches()).as("engine searches").isZero();
      assertThat(index.recordsScanned()).as("records scanned").isLessThanOrEqualTo(6);
    }
  }

  @Test
  void oneAgentsRecordsAmongAnotherAgentsThousandsAreScannedExactly() {
    var random = new Random(487);
    var team = MemoryScope.of("acme", "team");
    try (var index = VectorCollectionIndex.inMemory(DIMENSION);
        var exact = new BruteForceVectorIndex(DIMENSION)) {
      for (var i = 0; i < 5_000; i++) {
        var v = random(random);
        index.upsert(record(team.withAgent("planner"), "p" + i), v);
        exact.upsert(record(team.withAgent("planner"), "p" + i), v);
      }
      for (var i = 0; i < 3; i++) {
        var v = random(random);
        index.upsert(record(team.withAgent("coder"), "c" + i), v);
        exact.upsert(record(team.withAgent("coder"), "c" + i), v);
      }
      index.commit();
      var query = random(random);
      var filter = MemoryFilter.any().inScope(team).ownedByAnyOf(List.of("", "coder"));
      index.resetSearchWork();

      assertThat(index.search(query, 8, filter)).isEqualTo(exact.search(query, 8, filter));
      assertThat(index.engineSearches()).isZero();
      assertThat(index.recordsScanned()).isLessThanOrEqualTo(3);
    }
  }

  /**
   * CI review of 748eb31b: after a reopen the segment membership is filled from the collection on
   * the first selective search. Under concurrent searches that fill happens exactly once, and every
   * search gets the exact answer.
   */
  @Test
  void afterAReopenConcurrentSearchesFillTheMembershipOnceAndAgree(@TempDir Path root)
      throws Exception {
    var random = new Random(1433);
    var big = MemoryScope.of("acme", "big");
    var small = MemoryScope.of("acme", "small");
    var exact = new BruteForceVectorIndex(DIMENSION);
    try (var index = VectorCollectionIndex.persistentIn(root, DIMENSION)) {
      for (var i = 0; i < 2_000; i++) {
        var v = random(random);
        index.upsert(record(big, "b" + i), v);
        exact.upsert(record(big, "b" + i), v);
      }
      for (var i = 0; i < 5; i++) {
        var v = random(random);
        index.upsert(record(small, "s" + i), v);
        exact.upsert(record(small, "s" + i), v);
      }
      index.commit();
    }
    var query = random(random);
    var filter = MemoryFilter.any().inScope(small);
    var expected = exact.search(query, 10, filter);
    try (var reopened = VectorCollectionIndex.persistentIn(root, DIMENSION)) {
      var threads = 16;
      var pool = Executors.newFixedThreadPool(threads);
      try {
        var gate = new CountDownLatch(1);
        var answers = new ArrayList<Future<List<com.integrallis.memory.api.query.ScoredId>>>();
        for (var t = 0; t < threads; t++) {
          answers.add(
              pool.submit(
                  () -> {
                    gate.await();
                    return reopened.search(query, 10, filter);
                  }));
        }
        gate.countDown();
        for (var answer : answers) {
          assertThat(answer.get()).isEqualTo(expected);
        }
      } finally {
        pool.shutdownNow();
      }
      assertThat(reopened.membershipLoads()).isEqualTo(1);
      assertThat(reopened.engineSearches()).isZero();
    } finally {
      exact.close();
    }
  }
}
