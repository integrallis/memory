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
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.function.IntFunction;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * #500: record ids are unique within a segment, not across segments, so two tenants may hold the
 * same id; the summary tier writes {@code sum-s1} in every segment that consolidates. The vector
 * and text indexes keyed their entries by the bare id, so the second tenant's write replaced the
 * first tenant's entry, and erasing one tenant deleted the other's entry until a restart rebuilt
 * it. Run on both vector indexes, each with the semantic and the lexical retriever alone, so each
 * index is the only thing that can answer.
 */
class SharedIdAcrossSegmentsTest {

  private static final MemoryScope ACME = MemoryScope.of("acme", "jordan");
  private static final MemoryScope GLOBEX = MemoryScope.of("globex", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final int DIMENSION = 8;
  private static final String ACME_TEXT = "Acme ships the release on Monday.";
  private static final String GLOBEX_TEXT = "Globex ships the release on Friday.";

  private static float[] axis(int i) {
    var v = new float[DIMENSION];
    v[i] = 1;
    return v;
  }

  static Stream<Arguments> indexesAndRetrievers() {
    IntFunction<VectorIndex> brute = BruteForceVectorIndex::new;
    IntFunction<VectorIndex> vectors = VectorCollectionIndex::inMemory;
    return Stream.of(
        Arguments.of("brute force, semantic", brute, RetrievalSettings.defaults().semanticOnly()),
        Arguments.of("brute force, lexical", brute, RetrievalSettings.defaults().lexicalOnly()),
        Arguments.of("vectors, semantic", vectors, RetrievalSettings.defaults().semanticOnly()),
        Arguments.of("vectors, lexical", vectors, RetrievalSettings.defaults().lexicalOnly()));
  }

  /** Acme's "x" on axis 0 says Monday; Globex's "x" on axis 1 says Friday. */
  private static MemoryStore twoTenantsShareAnId(
      IntFunction<VectorIndex> index, RetrievalSettings settings) {
    var store =
        new MemoryStore(
            new InMemoryDocumentStore(), index.apply(DIMENSION), new Bm25TextIndex(), settings);
    var admission = AdmissionSettings.defaults().withoutSemanticDedup().withoutExactDedup();
    for (var entry :
        List.of(
            Map.entry(
                MemoryRecord.create("x", ACME, MemoryType.SEMANTIC, ACME_TEXT, human(), T0),
                axis(0)),
            Map.entry(
                MemoryRecord.create("x", GLOBEX, MemoryType.SEMANTIC, GLOBEX_TEXT, human(), T0),
                axis(1)))) {
      store.admit(
          entry.getKey(),
          entry.getValue(),
          admission,
          d -> {},
          T0,
          MemoryStore.CandidateAccess.system("test"));
    }
    return store;
  }

  private static Map<String, String> human() {
    return Map.of(WriteAuthority.KEY, "HUMAN");
  }

  private static List<String> recall(MemoryStore store, MemoryScope scope, String text, int axis) {
    return store
        .recall(scope, text, axis(axis), 5, MemoryFilter.any(), T0.plusSeconds(60), false)
        .stream()
        .map(MemoryRecord::content)
        .toList();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("indexesAndRetrievers")
  void eachTenantRecallsItsOwnRecord(
      String name, IntFunction<VectorIndex> index, RetrievalSettings settings) {
    try (var store = twoTenantsShareAnId(index, settings)) {
      assertThat(recall(store, ACME, "Monday release", 0))
          .as("acme's recall of its own x (%s)", name)
          .containsExactly(ACME_TEXT);
      assertThat(recall(store, GLOBEX, "Friday release", 1))
          .as("globex's recall of its own x (%s)", name)
          .containsExactly(GLOBEX_TEXT);
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("indexesAndRetrievers")
  void erasingOneTenantLeavesTheOtherTenantsEntryWithoutARestart(
      String name, IntFunction<VectorIndex> index, RetrievalSettings settings) {
    try (var store = twoTenantsShareAnId(index, settings)) {
      store.erase(ACME, "dsar-acme", T0.plusSeconds(30), "dpo@acme", true);
      assertThat(recall(store, ACME, "Monday release", 0))
          .as("acme after its erasure (%s)", name)
          .isEmpty();
      assertThat(recall(store, GLOBEX, "Friday release", 1))
          .as("globex's x after acme's erasure, with no restart (%s)", name)
          .containsExactly(GLOBEX_TEXT);
    }
  }
}
