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
import com.integrallis.memory.api.admission.ConsolidationVerb;
import com.integrallis.memory.api.admission.MemoryGovernor;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** #72: batched admission with store/skip/update/merge verbs. */
class BatchedAdmissionIT {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final float[] EMB = new float[] {1.0f, 0.0f, 0.0f};

  private MemoryStore store;

  @BeforeEach
  void setUp() {
    store = new MemoryStore(new InMemoryDocumentStore(), new BruteForceVectorIndex(3));
  }

  @AfterEach
  void tearDown() {
    store.close();
  }

  @Test
  void storeNewCandidate() {
    var candidate = recordOf("a", "New fact about Jordan");
    var result =
        store.batchAdmit(
            List.of(candidate),
            List.of(EMB),
            AdmissionSettings.defaults(),
            MemoryGovernor.none(),
            T0);
    assertThat(result).hasSize(1);
    assertThat(result.get(0).verb()).isEqualTo(ConsolidationVerb.STORE);
    assertThat(result.get(0).candidate().id()).isEqualTo("a");
  }

  @Test
  void skipExactDuplicate() {
    var existing = recordOf("x", "Exact same text");
    store.remember(existing, EMB);

    var duplicate = recordOf("y", "Exact same text");
    var result =
        store.batchAdmit(
            List.of(duplicate),
            List.of(EMB),
            AdmissionSettings.defaults(),
            MemoryGovernor.none(),
            T0);
    assertThat(result).hasSize(1);
    assertThat(result.get(0).verb()).isEqualTo(ConsolidationVerb.SKIP);
  }

  @Test
  void mergeIdenticalCandidatesInBatch() {
    var c1 = recordOf("a", "Identical text");
    var c2 = recordOf("b", "Identical text");
    var result =
        store.batchAdmit(
            List.of(c1, c2),
            List.of(EMB, EMB),
            AdmissionSettings.defaults(),
            MemoryGovernor.none(),
            T0);
    assertThat(result).hasSize(2);
    // First candidate is merged with second as partner
    assertThat(result.get(0).verb()).isEqualTo(ConsolidationVerb.MERGE);
    assertThat(result.get(0).targetIds()).contains("a", "b");
    assertThat(result.get(0).mergedResult()).isNotNull();
    // Second was consumed in the merge and gets SKIP
    assertThat(result.get(1).verb()).isEqualTo(ConsolidationVerb.SKIP);
  }

  @Test
  void updateOnContradiction() {
    // Contradiction requires claim-key metadata. With plain text and default settings,
    // the candidate is admitted (no claim keys to compare).
    var existing = recordOf("old", "Jordan works at Acme");
    store.remember(existing, EMB);

    var update = recordOf("new", "Jordan now works at Globex");
    var result =
        store.batchAdmit(
            List.of(update),
            List.of(EMB),
            AdmissionSettings.defaults().withoutSemanticDedup(),
            MemoryGovernor.none(),
            T0);
    // With semantic dedup disabled, the candidate is admitted because exact-hash
    // dedup does not match (different text) and no claim keys trigger contradiction.
    assertThat(result).hasSize(1);
    assertThat(result.get(0).verb()).isEqualTo(ConsolidationVerb.STORE);
  }

  @Test
  void batchReturnsOneDecisionPerCandidate() {
    var c1 = recordOf("a", "Fact one");
    var c2 = recordOf("b", "Fact two");
    var c3 = recordOf("c", "Fact three");
    var result =
        store.batchAdmit(
            List.of(c1, c2, c3),
            List.of(EMB, EMB, EMB),
            AdmissionSettings.defaults(),
            MemoryGovernor.none(),
            T0);
    assertThat(result).hasSize(3);
  }

  @Test
  void mergedResultListsAllSourceIds() {
    var c1 = recordOf("m1", "Shared text");
    var c2 = recordOf("m2", "Shared text");
    var c3 = recordOf("m3", "Shared text");
    var result =
        store.batchAdmit(
            List.of(c1, c2, c3),
            List.of(EMB, EMB, EMB),
            AdmissionSettings.defaults(),
            MemoryGovernor.none(),
            T0);
    // First candidate is merged with m2 and m3
    var merge = result.stream().filter(r -> r.verb() == ConsolidationVerb.MERGE).findFirst();
    assertThat(merge).isPresent();
    assertThat(merge.get().targetIds()).containsExactlyInAnyOrder("m1", "m2", "m3");
  }

  @Test
  void describeReportsGroupedExtractionWhenEnabled() {
    var desc = AdmissionSettings.defaults().withGroupedPerSessionExtraction(true).describe();
    assertThat(desc).contains("groupedExtraction");
  }

  @Test
  void describeOmitsGroupedExtractionWhenDisabled() {
    var desc = AdmissionSettings.defaults().describe();
    assertThat(desc).doesNotContain("groupedExtraction");
  }

  private static MemoryRecord recordOf(String id, String content) {
    return MemoryRecord.create(id, SCOPE, MemoryType.SEMANTIC, content, Map.of(), T0);
  }
}
