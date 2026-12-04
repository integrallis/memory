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
import com.integrallis.memory.api.store.VectorIndex;
import com.integrallis.memory.api.temporal.InvalidationClaim;
import com.integrallis.memory.api.temporal.InvalidationReason;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.function.IntFunction;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Review of #495: a record whose invalidation claims each arrive later and close earlier than the
 * last keeps every claim on the {@code _claims} frontier. A cap on that column (16) dropped the
 * claim a known-time between the first and second recordings reads, so the index thought the record
 * held, gave it the only slot at k=1, and hydration then dropped it: the unsecured recall returned
 * nothing where the brute-force index returned the record that did hold. Run on both indexes, so
 * the shape is pinned as the reference answers it.
 */
class RetroactiveClaimsRecallTest {

  private static final MemoryScope USER = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final int DIMENSION = 16;

  private static List<String> recallWith(IntFunction<VectorIndex> index, int claims) {
    try (var store =
        new MemoryStore(
            new InMemoryDocumentStore(),
            index.apply(DIMENSION),
            null,
            RetrievalSettings.defaults().semanticOnly())) {
      var settings = AdmissionSettings.defaults().withoutSemanticDedup().withoutExactDedup();
      var near = new float[DIMENSION];
      near[0] = 1;
      var far = new float[DIMENSION];
      far[0] = 0.8f;
      far[1] = 0.6f;
      for (var entry : Map.of("x", near, "y", far).entrySet()) {
        store.admit(
            MemoryRecord.create(
                entry.getKey(),
                USER,
                MemoryType.SEMANTIC,
                entry.getKey(),
                Map.of(WriteAuthority.KEY, "HUMAN"),
                T0),
            entry.getValue(),
            settings,
            d -> {},
            T0,
            MemoryStore.CandidateAccess.system("test"));
      }
      // Each claim recorded 1000 s after the last and closing 100 s before it.
      var atBase = T0.plusSeconds(10_000);
      for (var i = 0; i < claims; i++) {
        store.invalidate(
            USER,
            "x",
            InvalidationClaim.of(
                atBase.minusSeconds(i * 100L),
                InvalidationReason.RETRACTED,
                "w",
                T0.plusSeconds(100_000 + i * 1000L)));
      }
      // Known only the first claim: x closed at validAt, so only y held.
      var filter =
          MemoryFilter.any().validAt(T0.plusSeconds(10_000)).knownAt(T0.plusSeconds(100_500));
      return store.recall(USER, near, 1, filter, T0.plusSeconds(1_000_000)).stream()
          .map(MemoryRecord::id)
          .toList();
    }
  }

  @ParameterizedTest(name = "claims={0}")
  @ValueSource(ints = {1, 16, 17, 40})
  void theVectorsIndexRecallsWhatTheBruteForceIndexDoesWhateverTheClaimCount(int claims) {
    var expected = recallWith(BruteForceVectorIndex::new, claims);
    assertThat(expected).as("brute force").containsExactly("y");
    assertThat(recallWith(VectorCollectionIndex::inMemory, claims))
        .as("vectors index")
        .isEqualTo(expected);
  }
}
