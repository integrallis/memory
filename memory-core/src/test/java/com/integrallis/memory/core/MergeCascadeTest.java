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

import com.integrallis.memory.api.model.Derivation;
import com.integrallis.memory.api.model.DerivedSourcePolicy;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.provenance.EngineProvenance;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.api.temporal.InvalidationClaim;
import com.integrallis.memory.api.temporal.InvalidationReason;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * #532, owner decision "no cascade plus stand-in": a duplicate merge ({@code
 * Compaction.deduplicate}, or a dreamed merge through {@link MemoryStore#retireInFavourOf}) retires
 * a copy whose content lives on in its survivor, so it does not cascade to what was derived from
 * the copy. For derived reach the retired copy stands in for its survivor: when the survivor is
 * later forgotten or retired, the summary built over the copy is reached as if it cited the
 * survivor. Under both cascading policies.
 */
class MergeCascadeTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");
  private static final Instant NOW = Instant.parse("2026-06-01T00:00:00Z");
  private static final Instant LATER = NOW.plusSeconds(60);
  private static final String TEXT = "Jordan's badge number is 4417.";

  private MemoryStore store;

  @BeforeEach
  void setUp() {
    store =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(3),
            null,
            RetrievalSettings.defaults().semanticOnly());
  }

  @AfterEach
  void tearDown() {
    store.close();
  }

  private void remember(String id, String text, Map<String, String> metadata, float[] vector) {
    store.remember(
        MemoryRecord.create(id, SCOPE, MemoryType.SEMANTIC.id(), text, metadata, T0), vector);
  }

  /**
   * "early" and "late" say the same thing; "summary" was derived from "late" alone, and "both" from
   * "late" and the independent "other".
   */
  private void copiesAndSummaries() {
    store.remember(
        MemoryRecord.create("early", SCOPE, MemoryType.SEMANTIC.id(), TEXT, Map.of(), T0),
        new float[] {1, 0, 0});
    store.remember(
        MemoryRecord.create(
            "late", SCOPE, MemoryType.SEMANTIC.id(), TEXT, Map.of(), T0.plusSeconds(1)),
        new float[] {1, 0, 0});
    remember("other", "Jordan parks on level 3.", Map.of(), new float[] {0, 0, 1});
    remember(
        "summary",
        "Jordan's badge is 4417 (summary).",
        Map.of(Derivation.DERIVED_FROM_KEY, "late"),
        new float[] {0, 1, 0});
    remember(
        "both",
        "Jordan's badge is 4417 and Jordan parks on level 3.",
        Map.of(Derivation.DERIVED_FROM_KEY, "late,other"),
        new float[] {0, 0.7f, 0.7f});
  }

  private MemoryRecord get(String id) {
    return store.get(SCOPE, id).orElseThrow();
  }

  private boolean current(String id) {
    var record = get(id);
    return record.validity().isOpenValidity() && record.validity().isCurrentRecord();
  }

  private boolean flagged(String id) {
    return get(id).metadata().containsKey(Derivation.STALE_SOURCE_KEY);
  }

  private boolean retiredBySource(String id) {
    return get(id).validity().invalidations().stream()
        .anyMatch(claim -> claim.reason() == InvalidationReason.SOURCE_RETIRED);
  }

  enum Merge {
    DEDUPLICATE,
    DREAMED
  }

  /** Retires "late" in favour of "early", by the path named. */
  private void merge(Merge path) {
    switch (path) {
      case DEDUPLICATE -> {
        var stats = new Compaction("curation").deduplicate(store, SCOPE, 0.95, NOW);
        assertThat(stats.deduplicated()).isEqualTo(1);
      }
      case DREAMED -> {
        var survivor = get("early");
        var claim =
            InvalidationClaim.causedBy(
                    NOW, InvalidationReason.SUPERSEDED, survivor.contentHash(), "dreamer", NOW)
                .withProvenance("proposal-1");
        assertThat(store.retireInFavourOf(SCOPE, "late", "early", claim)).isTrue();
      }
    }
    assertThat(current("late")).isFalse();
    assertThat(get("late").metadata()).containsEntry(MemoryStore.SUPERSEDED_BY_KEY, "early");
  }

  private void policyAndMerge(DerivedSourcePolicy policy, Merge path) {
    store.derivedSourcePolicy(policy);
    copiesAndSummaries();
    merge(path);
  }

  @ParameterizedTest
  @EnumSource(
      value = DerivedSourcePolicy.class,
      names = {"FLAG", "RETIRE_EXCLUSIVE"})
  void aDeduplicationAloneLeavesTheSummaryUntouched(DerivedSourcePolicy policy) {
    policyAndMerge(policy, Merge.DEDUPLICATE);

    assertThat(current("summary")).as("the summary of the merged copy stays current").isTrue();
    assertThat(flagged("summary")).as("and is not marked staleSource").isFalse();
    assertThat(retiredBySource("summary")).isFalse();
    assertThat(flagged("both")).isFalse();
  }

  @ParameterizedTest
  @EnumSource(
      value = DerivedSourcePolicy.class,
      names = {"FLAG", "RETIRE_EXCLUSIVE"})
  void aDreamedMergeAloneLeavesTheSummaryUntouched(DerivedSourcePolicy policy) {
    policyAndMerge(policy, Merge.DREAMED);

    assertThat(current("summary")).as("the summary of the merged copy stays current").isTrue();
    assertThat(flagged("summary")).as("and is not marked staleSource").isFalse();
    assertThat(retiredBySource("summary")).isFalse();
    assertThat(flagged("both")).isFalse();
  }

  @ParameterizedTest
  @EnumSource(
      value = DerivedSourcePolicy.class,
      names = {"FLAG", "RETIRE_EXCLUSIVE"})
  void retiringTheSurvivorAfterADeduplicationReachesTheSummary(DerivedSourcePolicy policy) {
    policyAndMerge(policy, Merge.DEDUPLICATE);
    retireSurvivorAndExpectTheSummaryReached(policy);
  }

  @ParameterizedTest
  @EnumSource(
      value = DerivedSourcePolicy.class,
      names = {"FLAG", "RETIRE_EXCLUSIVE"})
  void retiringTheSurvivorAfterADreamedMergeReachesTheSummary(DerivedSourcePolicy policy) {
    policyAndMerge(policy, Merge.DREAMED);
    retireSurvivorAndExpectTheSummaryReached(policy);
  }

  private void retireSurvivorAndExpectTheSummaryReached(DerivedSourcePolicy policy) {
    assertThat(store.derivedAffectedBy(SCOPE, java.util.List.of("early")))
        .as("a forget's dry run of the survivor lists what the merged copy stands in for")
        .contains("summary", "both");

    assertThat(
            store.invalidate(
                SCOPE,
                "early",
                InvalidationClaim.of(LATER, InvalidationReason.RETRACTED, "jordan", LATER)))
        .isTrue();

    if (policy == DerivedSourcePolicy.RETIRE_EXCLUSIVE) {
      assertThat(current("summary")).as("every source of the summary is gone").isFalse();
      assertThat(retiredBySource("summary")).isTrue();
    } else {
      assertThat(current("summary")).isTrue();
      assertThat(get("summary").metadata().get(Derivation.STALE_SOURCE_KEY)).contains("late");
    }
    // "both" still has a current source, so it is flagged under either policy.
    assertThat(current("both")).isTrue();
    assertThat(get("both").metadata().get(Derivation.STALE_SOURCE_KEY)).contains("late");
  }

  /**
   * The stand-in counts as current while its survivor is: under {@code retire-exclusive}, retiring
   * the other source of a summary over a merged copy and an independent memory does not retire the
   * summary, because the merged copy's content still lives on in its survivor.
   */
  @ParameterizedTest
  @EnumSource(Merge.class)
  void aMergedCopyWhoseSurvivorIsCurrentStillSupportsItsSummary(Merge path) {
    policyAndMerge(DerivedSourcePolicy.RETIRE_EXCLUSIVE, path);

    store.invalidate(
        SCOPE, "other", InvalidationClaim.of(LATER, InvalidationReason.RETRACTED, "jordan", LATER));

    assertThat(current("both")).isTrue();
    assertThat(get("both").metadata().get(Derivation.STALE_SOURCE_KEY)).isEqualTo("other");
  }

  /** The merge marker is the engine's: no caller write may state it. */
  @org.junit.jupiter.api.Test
  void theMergeMarkerIsEngineProvenance() {
    assertThat(EngineProvenance.RESERVED_KEYS).contains("mergedInto");
  }
}
