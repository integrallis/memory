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

import com.integrallis.memory.api.admission.AdmissionDecision;
import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.MemoryGovernor;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.RepeatedTest;

/**
 * Mutation under concurrency: a pooled server and a parallel harness send admits from many threads,
 * and the write lock must make their interleavings indistinguishable from some serial order.
 * Repeated because a race that passes once has proven nothing.
 */
class ConcurrentAdmissionTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");

  private final MemoryStore store =
      new MemoryStore(
          new InMemoryDocumentStore(),
          new BruteForceVectorIndex(4),
          new Bm25TextIndex(),
          RetrievalSettings.defaults());

  @AfterEach
  void tearDown() {
    store.close();
  }

  private static float[] vectorFor(String text) {
    var vector = new float[4];
    vector[Math.floorMod(text.hashCode(), 4)] = 1;
    return vector;
  }

  private AdmissionDecision admit(MemoryRecord record) {
    return store.admit(
        record,
        vectorFor(record.content()),
        AdmissionSettings.defaults(),
        MemoryGovernor.none(),
        T0,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));
  }

  @RepeatedTest(5)
  void concurrentDistinctAdmitsAllLand() throws Exception {
    var tasks = new ArrayList<Callable<AdmissionDecision>>();
    for (var i = 0; i < 64; i++) {
      var record =
          MemoryRecord.create(
              "m-" + i, SCOPE, MemoryType.SEMANTIC, "distinct fact number " + i, Map.of(), T0);
      tasks.add(() -> admit(record));
    }

    List<Future<AdmissionDecision>> results;
    try (var pool = Executors.newFixedThreadPool(8)) {
      results = pool.invokeAll(tasks);
    }

    // The toy embedder hashes into four buckets, so unrelated texts legitimately collide and
    // some admits report NearDuplicate — which is still a write. The invariant under concurrency
    // is that every decision is a written one and every record is retrievable afterwards.
    for (var result : results) {
      assertThat(result.get())
          .isInstanceOfAny(AdmissionDecision.Admitted.class, AdmissionDecision.NearDuplicate.class);
    }
    for (var i = 0; i < 64; i++) {
      assertThat(store.get(SCOPE, "m-" + i)).isPresent();
    }
  }

  @RepeatedTest(5)
  void concurrentIdenticalAdmitsYieldExactlyOneAdmission() throws Exception {
    var tasks = new ArrayList<Callable<AdmissionDecision>>();
    for (var i = 0; i < 16; i++) {
      var record =
          MemoryRecord.create(
              "dup-" + i,
              SCOPE,
              MemoryType.SEMANTIC,
              "the same fact, stored 16 times",
              Map.of(),
              T0);
      tasks.add(() -> admit(record));
    }

    List<Future<AdmissionDecision>> results;
    try (var pool = Executors.newFixedThreadPool(8)) {
      results = pool.invokeAll(tasks);
    }

    var admitted = 0;
    var duplicates = 0;
    for (var result : results) {
      switch (result.get()) {
        case AdmissionDecision.Admitted ignored -> admitted++;
        case AdmissionDecision.ExactDuplicate ignored -> duplicates++;
        default -> throw new AssertionError("unexpected decision under identical admits");
      }
    }
    // The whole point of serialized decisions: some one thread won, everyone else saw the winner.
    assertThat(admitted).isEqualTo(1);
    assertThat(duplicates).isEqualTo(15);
  }
}
