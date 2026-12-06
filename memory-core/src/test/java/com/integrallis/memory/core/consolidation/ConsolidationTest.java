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
package com.integrallis.memory.core.consolidation;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.MemoryGovernor;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.inference.Summarizer;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.api.temporal.InvalidationReason;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * The consolidation tier's contract: streamed sources become a hierarchy of derived memories with a
 * full derivation trail, and the global understanding is versioned by supersession — never
 * overwritten, never deleted.
 */
class ConsolidationTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "reader");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");

  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var vector = new float[4];
          vector[Math.floorMod(text.hashCode(), 4)] = 1;
          return vector;
        }

        @Override
        public int dimension() {
          return 4;
        }
      };

  /** Deterministic: concatenates the first word of each source under the instruction's tier. */
  private static final Summarizer SUMMARIZER =
      (texts, instruction) ->
          "condensed["
              + texts.size()
              + "]: "
              + String.join(" ", texts.stream().map(t -> t.split(" ")[0]).toList());

  private final MemoryStore store =
      new MemoryStore(
          new InMemoryDocumentStore(),
          new BruteForceVectorIndex(4),
          new Bm25TextIndex(),
          RetrievalSettings.defaults());

  private final Consolidation tier =
      Consolidation.over(store, SUMMARIZER, EMBEDDER, SCOPE, 2, 2, "consolidation");

  @AfterEach
  void tearDown() {
    store.close();
  }

  private void storeChunk(String id, String content, Instant at) {
    store.admit(
        MemoryRecord.create(id, SCOPE, MemoryType.SEMANTIC, content, Map.of(), at),
        EMBEDDER.embed(content),
        AdmissionSettings.defaults(),
        MemoryGovernor.none(),
        at,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));
  }

  @Test
  void streamedSourcesBecomeAHierarchyWithDerivationTrails() {
    // 4 chunks; sectionSize=2, arcSize=2 -> 2 sections, 1 arc, 1 global.
    for (var i = 1; i <= 4; i++) {
      storeChunk("c" + i, "chapter" + i + " events unfold", T0);
      tier.onSourceStored("c" + i, T0);
    }

    var sections =
        store.records(SCOPE).stream()
            .filter(r -> r.typeId().equals(Consolidation.SECTION_TYPE))
            .toList();
    assertThat(sections).hasSize(2);
    assertThat(sections)
        .allSatisfy(
            section -> {
              assertThat(section.metadata()).containsKey(Consolidation.DERIVED_FROM_KEY);
              assertThat(section.metadata().get(Consolidation.LEVEL_KEY)).isEqualTo("1");
            });
    // Sources are named, so every summary sentence is checkable against what it condensed.
    assertThat(sections.getFirst().metadata().get(Consolidation.DERIVED_FROM_KEY))
        .isEqualTo("c1,c2");

    var arcs =
        store.records(SCOPE).stream()
            .filter(r -> r.typeId().equals(Consolidation.ARC_TYPE))
            .toList();
    assertThat(arcs).hasSize(1);
    assertThat(arcs.getFirst().metadata().get(Consolidation.DERIVED_FROM_KEY))
        .isEqualTo("sum-s1,sum-s2");

    assertThat(tier.globalSummaryId()).isNotNull();
    var global = store.get(SCOPE, tier.globalSummaryId()).orElseThrow();
    assertThat(global.typeId()).isEqualTo(Consolidation.GLOBAL_TYPE);
    assertThat(global.content()).startsWith("condensed[");
  }

  @Test
  void theGlobalSummaryIsVersionedBySupersessionNotOverwritten() {
    for (var i = 1; i <= 4; i++) {
      storeChunk("c" + i, "chapter" + i + " early", T0);
      tier.onSourceStored("c" + i, T0);
    }
    var firstGlobal = tier.globalSummaryId();

    for (var i = 5; i <= 8; i++) {
      storeChunk("c" + i, "chapter" + i + " later", T0);
      tier.onSourceStored("c" + i, T0);
    }
    var secondGlobal = tier.globalSummaryId();

    assertThat(secondGlobal).isNotEqualTo(firstGlobal);
    // The old global understanding survives, retired under a SUPERSEDED claim naming its heir.
    var retired = store.get(SCOPE, firstGlobal).orElseThrow();
    assertThat(retired.validity().isValidAt(Instant.parse("2026-04-01T00:00:00Z"))).isFalse();
    assertThat(retired.validity().invalidations())
        .singleElement()
        .satisfies(claim -> assertThat(claim.reason()).isEqualTo(InvalidationReason.SUPERSEDED));
    // And the fresh one covers both arcs.
    var fresh = store.get(SCOPE, secondGlobal).orElseThrow();
    assertThat(fresh.metadata().get(Consolidation.DERIVED_FROM_KEY)).isEqualTo("sum-a1,sum-a2");
  }

  @Test
  void flushClosesTheTailSoTheGlobalCoversEverything() {
    // 3 chunks with sectionSize=2: one full section, one pending source at the end.
    for (var i = 1; i <= 3; i++) {
      storeChunk("c" + i, "chapter" + i + " tail", T0);
      tier.onSourceStored("c" + i, T0);
    }
    var derived = tier.flush(T0);

    assertThat(derived).isNotEmpty();
    var global = store.get(SCOPE, tier.globalSummaryId()).orElseThrow();
    // Both sections (the full one and the flushed tail) reached the global through the arc.
    var arc = store.get(SCOPE, "sum-a1").orElseThrow();
    assertThat(arc.metadata().get(Consolidation.DERIVED_FROM_KEY)).isEqualTo("sum-s1,sum-s2");
    assertThat(global.metadata().get(Consolidation.DERIVED_FROM_KEY)).contains("sum-a1");
  }

  @Test
  void concurrentSourceArrivalsNeverDropOrDuplicateDerivationTrails() throws Exception {
    for (var i = 1; i <= 32; i++) {
      storeChunk("c" + i, "chapter" + i + " concurrent", T0);
    }
    var tasks = new java.util.ArrayList<java.util.concurrent.Callable<Object>>();
    for (var i = 1; i <= 32; i++) {
      var id = "c" + i;
      tasks.add(() -> tier.onSourceStored(id, T0));
    }
    try (var pool = java.util.concurrent.Executors.newFixedThreadPool(8)) {
      for (var f : pool.invokeAll(tasks)) {
        f.get();
      }
    }
    tier.flush(T0);

    // Every source id appears in exactly one section's derivation trail — none lost, none doubled.
    var derivedFrom =
        store.records(SCOPE).stream()
            .filter(r -> r.typeId().equals(Consolidation.SECTION_TYPE))
            .flatMap(
                r ->
                    java.util.Arrays.stream(
                        r.metadata().get(Consolidation.DERIVED_FROM_KEY).split(",")))
            .toList();
    assertThat(derivedFrom).hasSize(32);
    assertThat(derivedFrom).doesNotHaveDuplicates();
  }

  /**
   * #227: tiers are built lazily per segment, so after a restart a new tier works over a store that
   * already holds summaries. Its first section must not reuse an id the store holds, or the earlier
   * summary and its derivation trail are replaced.
   */
  @Test
  void aTierRebuiltOverAPersistedStoreNeverOverwritesAnEarlierSummary() {
    for (var i = 1; i <= 2; i++) {
      storeChunk("c" + i, "chapter" + i + " before", T0);
      tier.onSourceStored("c" + i, T0);
    }
    var first = store.get(SCOPE, "sum-s1").orElseThrow();

    var rebuilt = Consolidation.over(store, SUMMARIZER, EMBEDDER, SCOPE, 2, 2, "consolidation");
    String derived = null;
    for (var i = 3; i <= 4; i++) {
      storeChunk("c" + i, "chapter" + i + " after", T0);
      var ids = rebuilt.onSourceStored("c" + i, T0);
      if (!ids.isEmpty()) {
        derived = ids.getFirst();
      }
    }

    assertThat(derived).isNotNull().isNotEqualTo("sum-s1");
    var kept = store.get(SCOPE, "sum-s1").orElseThrow();
    assertThat(kept.content()).isEqualTo(first.content());
    assertThat(kept.metadata().get(Consolidation.DERIVED_FROM_KEY)).isEqualTo("c1,c2");
    assertThat(
            store.records(SCOPE).stream()
                .filter(r -> r.typeId().equals(Consolidation.SECTION_TYPE))
                .count())
        .isEqualTo(2);
  }

  /**
   * #228: a tier rebuilt after a restart starts with no global id, so the first global it derives
   * stands beside the one derived before the restart instead of superseding it.
   */
  @Test
  void aTierRebuiltOverAPersistedStoreSupersedesTheGlobalItFinds() {
    for (var i = 1; i <= 4; i++) {
      storeChunk("c" + i, "chapter" + i + " before", T0);
      tier.onSourceStored("c" + i, T0);
    }
    assertThat(tier.globalSummaryId()).isNotNull();

    var rebuilt = Consolidation.over(store, SUMMARIZER, EMBEDDER, SCOPE, 2, 2, "consolidation");
    for (var i = 5; i <= 8; i++) {
      storeChunk("c" + i, "chapter" + i + " after", T0);
      rebuilt.onSourceStored("c" + i, T0);
    }

    var later = Instant.parse("2026-04-01T00:00:00Z");
    assertThat(
            store.records(SCOPE).stream()
                .filter(r -> r.typeId().equals(Consolidation.GLOBAL_TYPE))
                .filter(r -> r.validity().isValidAt(later))
                .map(MemoryRecord::id)
                .toList())
        .as("current global summaries after the restart")
        .containsExactly(rebuilt.globalSummaryId());
  }

  /**
   * #228: a source and a section pending when the process stopped are carried by the rebuilt tier:
   * the next section condenses the pending source with the new one, and the next arc includes the
   * pending section.
   */
  @Test
  void aTierRebuiltOverAPersistedStoreKeepsItsPendingSourcesAndSections() {
    for (var i = 1; i <= 3; i++) {
      storeChunk("c" + i, "chapter" + i + " before", T0);
      tier.onSourceStored("c" + i, T0);
    }
    // sum-s1 (c1, c2) waits for a second section; c3 waits for a second source.

    var rebuilt = Consolidation.over(store, SUMMARIZER, EMBEDDER, SCOPE, 2, 2, "consolidation");
    storeChunk("c4", "chapter4 after", T0);
    var derived = rebuilt.onSourceStored("c4", T0);

    assertThat(derived).hasSize(3);
    assertThat(store.get(SCOPE, derived.get(0)).orElseThrow().metadata())
        .containsEntry(Consolidation.DERIVED_FROM_KEY, "c3,c4");
    assertThat(store.get(SCOPE, derived.get(1)).orElseThrow().metadata())
        .containsEntry(Consolidation.DERIVED_FROM_KEY, "sum-s1," + derived.get(0));
    assertThat(rebuilt.globalSummaryId()).isEqualTo(derived.get(2));
  }

  /**
   * The server builds a segment's tier lazily, on the first record offered to it, and that record
   * is already in the store. The rebuild (#228) finds it pending, and the offer that built the tier
   * must not add it a second time: the first section condensed the same record twice and read "this
   * one sentence repeated twice" (found in #276's e2e run).
   */
  @Test
  void aRecordOfferedToTheTierItsStoreJustBuiltIsCondensedOnce() {
    storeChunk("c1", "chapter1 opens", T0);
    var lazy = Consolidation.over(store, SUMMARIZER, EMBEDDER, SCOPE, 2, 2, "consolidation");
    lazy.onSourceStored("c1", T0);
    storeChunk("c2", "chapter2 follows", T0);
    var derived = lazy.onSourceStored("c2", T0);

    assertThat(derived).hasSize(1);
    assertThat(store.get(SCOPE, derived.getFirst()).orElseThrow().metadata())
        .containsEntry(Consolidation.DERIVED_FROM_KEY, "c1,c2");
  }

  /**
   * #279 / #282: a tier offered an instant earlier than its current global's (a haystack whose
   * sessions arrive out of date order) used to throw when it superseded that global. The tier must
   * accept it, and the earlier global must still be superseded, never left current beside the new
   * one.
   */
  @Test
  void aGlobalRefreshAtAnEarlierInstantSupersedesWithoutThrowing() {
    var late = T0.plusSeconds(86_400 * 30);
    for (var i = 1; i <= 4; i++) {
      storeChunk("late" + i, "late" + i + " events", late);
      tier.onSourceStored("late" + i, late);
    }
    var first = tier.globalSummaryId();
    for (var i = 1; i <= 4; i++) {
      storeChunk("early" + i, "early" + i + " events", T0);
      tier.onSourceStored("early" + i, T0);
    }
    var second = tier.globalSummaryId();
    assertThat(second).isNotEqualTo(first);
    var globals =
        store.records(SCOPE).stream()
            .filter(r -> r.typeId().equals(Consolidation.GLOBAL_TYPE))
            .filter(r -> r.validity().isOpenValidity() && r.validity().isCurrentRecord())
            .toList();
    assertThat(globals).extracting(MemoryRecord::id).containsExactly(second);
  }

  @Test
  void summaryTypesAreDiscoveredOnTheClasspath() {
    var registry = com.integrallis.memory.core.types.TypeRegistry.discover();
    assertThat(registry.spec(Consolidation.SECTION_TYPE)).isPresent();
    assertThat(registry.spec(Consolidation.ARC_TYPE)).isPresent();
    assertThat(registry.spec(Consolidation.GLOBAL_TYPE)).isPresent();
  }
}
