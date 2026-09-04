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
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Every retrieval technique can be switched off independently, so a benchmark can attribute a
 * result to a stage rather than to the pipeline as a whole.
 *
 * <p>What these tests assert is that each switch is <em>observable</em>: flipping it changes what
 * comes back. A toggle that silently does nothing is worse than no toggle, because a measurement
 * taken through it would look like evidence that the stage does not matter when in fact the stage
 * never ran.
 */
class AblationTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant NOW = Instant.parse("2026-04-01T00:00:00Z");

  private MemoryStore storeWith(RetrievalSettings settings) {
    var store =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(3),
            new Bm25TextIndex(),
            settings);
    // The two retrievers deliberately disagree: "keyword" shares every term with the query but
    // points away from it, "vector" shares no term but points straight at it.
    store.remember(
        MemoryRecord.create(
            "keyword", SCOPE, MemoryType.SEMANTIC, "quarterly revenue report", Map.of(), T0),
        new float[] {0, 0, 1});
    store.remember(
        MemoryRecord.create(
            "vector", SCOPE, MemoryType.SEMANTIC, "unrelated wording entirely", Map.of(), T0),
        new float[] {1, 0, 0});
    return store;
  }

  private List<String> recall(RetrievalSettings settings, int k) {
    try (var store = storeWith(settings)) {
      return store
          .recall(
              SCOPE, "quarterly revenue report", new float[] {1, 0, 0}, k, MemoryFilter.any(), NOW)
          .stream()
          .map(MemoryRecord::id)
          .toList();
    }
  }

  @Test
  void isolatingTheSemanticRetrieverExcludesWhatOnlyKeywordsFind() {
    assertThat(recall(RetrievalSettings.defaults().semanticOnly(), 1)).containsExactly("vector");
  }

  @Test
  void isolatingTheLexicalRetrieverExcludesWhatOnlyEmbeddingsFind() {
    assertThat(recall(RetrievalSettings.defaults().lexicalOnly(), 1)).containsExactly("keyword");
  }

  @Test
  void theHybridFindsWhatEachRetrieverAloneWouldMiss() {
    assertThat(recall(RetrievalSettings.defaults().hybrid(), 2))
        .containsExactlyInAnyOrder("keyword", "vector");
  }

  @Test
  void aPipelineWithNoRetrieverIsRejectedRatherThanReturningNothing() {
    // Silently returning empty results would read as a measured zero rather than a broken setup.
    assertThatIllegalArgumentException()
        .isThrownBy(
            () -> new RetrievalSettings(false, false, 0.0f, 4, 60, true, 0.8, false, 0.7, 0.0));
  }

  @Test
  void switchingRecencyOffChangesTheOrderItWouldHaveImposed() {
    // The ids are chosen so the alphabetical tie-break disagrees with the recency ordering.
    // Were they to agree, this test would pass even if the toggle did nothing at all.
    var settings = RetrievalSettings.defaults().semanticOnly();

    assertThat(agedRecall(settings)).containsExactly("zeta-fresh", "alpha-stale");
    assertThat(agedRecall(settings.withoutRecency())).containsExactly("alpha-stale", "zeta-fresh");
  }

  /** Two equally relevant memories of very different ages, recalled under the given settings. */
  private List<String> agedRecall(RetrievalSettings settings) {
    try (var store =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(3),
            new Bm25TextIndex(),
            settings)) {
      remember(store, "alpha-stale", "same", Duration.ofDays(1000), 1, 0, 0);
      remember(store, "zeta-fresh", "same", Duration.ofHours(1), 1, 0, 0);
      return store.recall(SCOPE, "same", new float[] {1, 0, 0}, 2, MemoryFilter.any(), NOW).stream()
          .map(MemoryRecord::id)
          .toList();
    }
  }

  @Test
  void switchingDiversityOnDemotesANearDuplicateBelowSomethingDifferent() {
    // "echo" says almost exactly what "best" says. Ranked on relevance alone it takes second place;
    // the point of the diversity stage is that a third distinct memory is worth more than a repeat.
    var settings = RetrievalSettings.defaults().semanticOnly();

    assertThat(duplicateRecall(settings.withoutDiversity()))
        .containsExactly("best", "echo", "other");
    assertThat(duplicateRecall(settings.withDiversity(0.1)))
        .containsExactly("best", "other", "echo");
  }

  private List<String> duplicateRecall(RetrievalSettings settings) {
    try (var store =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(3),
            new Bm25TextIndex(),
            settings)) {
      remember(store, "best", "a", Duration.ZERO, 1, 0, 0);
      remember(store, "echo", "a", Duration.ZERO, 0.99f, 0.1f, 0);
      remember(store, "other", "a", Duration.ZERO, 0.5f, 0.87f, 0);
      return store.recall(SCOPE, "a", new float[] {1, 0, 0}, 3, MemoryFilter.any(), NOW).stream()
          .map(MemoryRecord::id)
          .toList();
    }
  }

  private void remember(
      MemoryStore store, String id, String content, Duration age, float... embedding) {
    store.remember(
        MemoryRecord.create(id, SCOPE, MemoryType.SEMANTIC, content, Map.of(), NOW.minus(age)),
        embedding);
  }

  @Test
  void importanceWeightingIsObservableAndOffByDefault() {
    // The house rule: a switch that silently does nothing produces a measurement reading "this
    // stage doesn't matter" when the truth is "this stage never ran". So the knob must be visible
    // in the recorded configuration AND must change an outcome when turned on.
    assertThat(RetrievalSettings.defaults().importanceWeight()).isZero();
    assertThat(RetrievalSettings.defaults().describe()).doesNotContain("importance");
    assertThat(RetrievalSettings.defaults().withImportance(0.5).describe()).contains("importance");

    try (var plain =
            new MemoryStore(
                new InMemoryDocumentStore(),
                new BruteForceVectorIndex(3),
                new Bm25TextIndex(),
                RetrievalSettings.defaults().withoutRecency());
        var weighted =
            new MemoryStore(
                new InMemoryDocumentStore(),
                new BruteForceVectorIndex(3),
                new Bm25TextIndex(),
                RetrievalSettings.defaults().withoutRecency().withImportance(0.9))) {
      // Two memories a query matches almost equally, one marked far more important.
      for (var store : List.of(plain, weighted)) {
        store.remember(
            MemoryRecord.create("trivial", SCOPE, MemoryType.SEMANTIC, "alpha note", Map.of(), NOW)
                .withImportance(0.1),
            new float[] {1.0f, 0.0f, 0.0f});
        store.remember(
            MemoryRecord.create("crucial", SCOPE, MemoryType.SEMANTIC, "alpha note", Map.of(), NOW)
                .withImportance(0.99),
            new float[] {0.99f, 0.14f, 0.0f});
      }

      var query = new float[] {1.0f, 0.0f, 0.0f};
      var withoutWeighting = plain.recall(SCOPE, query, 2, MemoryFilter.any(), NOW).getFirst().id();
      var withWeighting = weighted.recall(SCOPE, query, 2, MemoryFilter.any(), NOW).getFirst().id();

      assertThat(withoutWeighting).isEqualTo("trivial"); // pure relevance
      assertThat(withWeighting).isEqualTo("crucial"); // importance earned its place
    }
  }

  @Test
  void fusionSmoothingDefaultsToTheMeasuredValueRatherThanTheInheritedOne() {
    // Pinned so that reverting to the literature's 60 is a deliberate act with a reason, not a
    // silent drift back. Measured 2026-09-02 across MuSiQue, HotpotQA and 2WikiMultihopQA: k=1 was
    // better than or equal to k=60 on recall@5 and MRR on all three, and worse on none.
    assertThat(RetrievalSettings.defaults().fusionSmoothing()).isEqualTo(1);
  }

  @Test
  void everySettingAppearsInTheDescriptionRecordedBesideAResult() {
    // A measurement whose configuration was not recorded cannot be reproduced or compared.
    var description =
        RetrievalSettings.defaults()
            .semanticOnly()
            .withSimilarityFloor(0.25f)
            .withDiversity(0.6)
            .describe();

    assertThat(description).contains("semantic", "floor=0.25", "rrfK=1", "λ=0.60");
    assertThat(RetrievalSettings.defaults().withoutRecency().describe()).contains("recency=off");
    assertThat(RetrievalSettings.defaults().describe()).contains("hybrid", "diversity=off");
  }

  @Test
  void settingsOutsideTheirValidRangeAreRejectedAtConstruction() {
    var defaults = RetrievalSettings.defaults();
    assertThatIllegalArgumentException().isThrownBy(() -> defaults.withRecency(1.5));
    assertThatIllegalArgumentException().isThrownBy(() -> defaults.withDiversity(Double.NaN));
    assertThatIllegalArgumentException().isThrownBy(() -> defaults.withOverFetch(0));
    assertThatIllegalArgumentException().isThrownBy(() -> defaults.withFusionSmoothing(0));
    assertThatIllegalArgumentException().isThrownBy(() -> defaults.withSimilarityFloor(Float.NaN));
  }
}
