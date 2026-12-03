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
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * "At or above the threshold" holds at the threshold (class 2, scale and unit). Index scores are
 * {@code float} and thresholds are {@code double}; the cosine an index computes for a pair at
 * exactly 0.9 is the float nearest 0.9, which is 0.89999998 and below the double 0.9, so a pair
 * sitting exactly on the documented bound was treated as below it.
 */
class SimilarityBoundaryTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant T1 = Instant.parse("2026-04-01T00:00:00Z");

  /** A unit vector at cosine 0.9 from (1, 0, 0), as close as float arithmetic allows. */
  private static final float[] AT_POINT_NINE = {0.9f, (float) Math.sqrt(1 - 0.81), 0f};

  private final MemoryStore store =
      new MemoryStore(
          new InMemoryDocumentStore(),
          new BruteForceVectorIndex(3),
          null,
          RetrievalSettings.defaults().semanticOnly());

  @AfterEach
  void tearDown() {
    store.close();
  }

  private MemoryRecord record(String id, String content, Instant at) {
    return MemoryRecord.create(id, SCOPE, MemoryType.SEMANTIC, content, Map.of(), at);
  }

  @Test
  void theIndexScoresThePairAtTheFloatNearestTheThreshold() {
    // The premise, asserted so the two tests below cannot pass or fail for another reason.
    store.remember(record("m1", "Jordan likes to be emailed.", T0), new float[] {1, 0, 0});
    var hit =
        store.searchVectors(new float[] {1, 0, 0}, 5, MemoryFilter.any()).stream()
            .filter(scored -> scored.id().equals("m1"))
            .findFirst()
            .orElseThrow();
    store.remember(record("m2", "Jordan prefers contact by email.", T0), AT_POINT_NINE);
    var atBound =
        store.searchVectors(new float[] {1, 0, 0}, 5, MemoryFilter.any()).stream()
            .filter(scored -> scored.id().equals("m2"))
            .findFirst()
            .orElseThrow();

    assertThat(hit.score()).isEqualTo(1.0f);
    assertThat(atBound.score()).isEqualTo(0.9f);
  }

  @Test
  void admissionReportsANeighbourExactlyAtTheNearDuplicateThreshold() {
    var settings = AdmissionSettings.defaults().withNearDuplicateSimilarity(0.9);
    store.admit(
        record("m1", "Jordan likes to be emailed.", T0),
        new float[] {1, 0, 0},
        settings,
        MemoryGovernor.none(),
        T1,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));

    var decision =
        store.admit(
            record("m2", "Jordan prefers contact by email.", T0),
            AT_POINT_NINE,
            settings,
            MemoryGovernor.none(),
            T1,
            com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                "test: writes the engine directly"));

    assertThat(decision).isInstanceOf(AdmissionDecision.NearDuplicate.class);
  }

  @Test
  void deduplicationRetiresARestatementExactlyAtTheThreshold() {
    store.remember(record("first", "Jordan likes to be emailed.", T0), new float[] {1, 0, 0});
    store.remember(record("later", "Jordan prefers contact by email.", T1), AT_POINT_NINE);

    var stats = new Compaction("curation").deduplicate(store, SCOPE, 0.9, T1.plusSeconds(60));

    assertThat(stats.deduplicated()).isEqualTo(1);
  }
}
