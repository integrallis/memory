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

import com.integrallis.memory.api.inference.Summarizer;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.api.temporal.InvalidationReason;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Curation that never destroys: restatements and stale episodes stop surfacing, and every one of
 * them is still answerable as of when it was believed.
 */
class CompactionTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");
  private static final Instant NOW = Instant.parse("2026-06-01T00:00:00Z");

  private static final Summarizer SUMMARIZER =
      (texts, instruction) -> "Consolidated " + texts.size() + " older memories.";

  private final MemoryStore store =
      new MemoryStore(
          new InMemoryDocumentStore(),
          new BruteForceVectorIndex(3),
          new Bm25TextIndex(),
          RetrievalSettings.defaults());
  private final Compaction compaction = new Compaction("curation");

  @AfterEach
  void tearDown() {
    store.close();
  }

  private void remember(String id, String content, Instant at, float... vector) {
    remember(id, content, MemoryType.SEMANTIC.id(), at, vector);
  }

  private void rememberClaim(
      String id, String subject, String predicate, String object, Instant at, float... vector) {
    store.remember(
        MemoryRecord.create(
            id,
            SCOPE,
            MemoryType.SEMANTIC.id(),
            object,
            Map.of(
                com.integrallis.memory.core.graph.ClaimGraph.SUBJECT_KEY, subject,
                com.integrallis.memory.core.graph.ClaimGraph.PREDICATE_KEY, predicate,
                com.integrallis.memory.core.graph.ClaimGraph.OBJECT_KEY, object),
            at),
        vector);
  }

  private void remember(String id, String content, String typeId, Instant at, float... vector) {
    store.remember(MemoryRecord.create(id, SCOPE, typeId, content, Map.of(), at), vector);
  }

  // --- deduplication -------------------------------------------------------

  @Test
  void aRestatementRetiresInFavourOfTheOriginal() {
    remember("original", "Jordan prefers window seats.", T0, 1.0f, 0.0f, 0.0f);
    remember(
        "restatement",
        "Jordan likes to sit by the window.",
        T0.plus(Duration.ofDays(30)),
        0.99f,
        0.14f,
        0.0f);

    var stats = compaction.deduplicate(store, SCOPE, 0.95, NOW);

    assertThat(stats.deduplicated()).isEqualTo(1);
    assertThat(stats.changedAnything()).isTrue();
    // The later restatement stops surfacing...
    assertThat(store.recall(SCOPE, new float[] {1, 0, 0}, 5, MemoryFilter.any(), NOW))
        .extracting(MemoryRecord::id)
        .containsExactly("original");
    // ...but is still there, retired under a claim that names what superseded it.
    var retiredRecord = store.get(SCOPE, "restatement").orElseThrow();
    assertThat(retiredRecord.validity().isValidAt(NOW)).isFalse();
    var claim = retiredRecord.validity().invalidations().iterator().next();
    assertThat(claim.reason()).isEqualTo(InvalidationReason.SUPERSEDED);
    assertThat(claim.causeContentHash())
        .contains(store.get(SCOPE, "original").orElseThrow().contentHash());
  }

  @Test
  void theEarlierMemorySurvivesNotTheLater() {
    // Security-shaped: keeping the newest would make "write last, write often" a takeover.
    remember("first", "Jordan works at Initech.", T0, 1.0f, 0.0f, 0.0f);
    remember("later", "Jordan works at Initech.", T0.plus(Duration.ofDays(60)), 1.0f, 0.0f, 0.0f);

    compaction.deduplicate(store, SCOPE, 0.95, NOW);

    assertThat(store.get(SCOPE, "first").orElseThrow().validity().isValidAt(NOW)).isTrue();
    assertThat(store.get(SCOPE, "later").orElseThrow().validity().isValidAt(NOW)).isFalse();
  }

  @Test
  void distinctMemoriesAreLeftAlone() {
    remember("m1", "Jordan prefers window seats.", T0, 1.0f, 0.0f, 0.0f);
    remember("m2", "Jordan is allergic to peanuts.", T0, 0.0f, 1.0f, 0.0f);

    var stats = compaction.deduplicate(store, SCOPE, 0.95, NOW);

    assertThat(stats.deduplicated()).isZero();
    assertThat(stats.changedAnything()).isFalse();
  }

  @Test
  void deduplicationDoesNotCrossMemoryTypes() {
    // Identical vectors, different types: an audit note is not a duplicate of the fact it records.
    remember("fact", "Jordan prefers window seats.", MemoryType.SEMANTIC.id(), T0, 1f, 0f, 0f);
    remember(
        "note",
        "Jordan prefers window seats.",
        "forge.deliberation",
        T0.plusSeconds(60),
        1f,
        0f,
        0f);

    assertThat(compaction.deduplicate(store, SCOPE, 0.95, NOW).deduplicated()).isZero();
  }

  @Test
  void deduplicationIsIdempotent() {
    remember("original", "Jordan prefers window seats.", T0, 1.0f, 0.0f, 0.0f);
    remember("restatement", "Jordan likes windows.", T0.plusSeconds(60), 0.99f, 0.14f, 0.0f);

    compaction.deduplicate(store, SCOPE, 0.95, NOW);
    assertThat(compaction.deduplicate(store, SCOPE, 0.95, NOW).deduplicated()).isZero();
  }

  // --- consolidation -------------------------------------------------------

  @Test
  void oldEpisodesFoldIntoASummaryThatNamesItsSources() {
    for (var i = 0; i < 5; i++) {
      remember(
          "e" + i,
          "Attended standup on day " + i,
          MemoryType.EPISODIC.id(),
          T0.plus(Duration.ofDays(i)),
          1.0f,
          i * 0.01f,
          0.0f);
    }

    var stats =
        compaction.consolidateOlderThan(
            store,
            SCOPE,
            MemoryType.EPISODIC.id(),
            Duration.ofDays(30),
            3,
            SUMMARIZER,
            text -> new float[] {0.5f, 0.5f, 0.0f},
            NOW);

    assertThat(stats.consolidated()).isEqualTo(5);
    assertThat(stats.summariesWritten()).isEqualTo(1);

    var summary =
        store.records(SCOPE).stream()
            .filter(
                record ->
                    "CONSOLIDATION"
                        .equals(
                            record
                                .metadata()
                                .get(com.integrallis.memory.api.provenance.WriteAuthority.KEY)))
            .findFirst()
            .orElseThrow();
    // The derivation trail is what makes the summarization's detail loss recoverable.
    assertThat(summary.metadata().get(Compaction.DERIVED_FROM_KEY)).isEqualTo("e0,e1,e2,e3,e4");
    for (var i = 0; i < 5; i++) {
      var folded = store.get(SCOPE, "e" + i).orElseThrow();
      assertThat(folded.validity().isValidAt(NOW)).isFalse();
      assertThat(folded.content()).contains("standup"); // retired, never destroyed
    }
  }

  @Test
  void claimsAreSkippedDuringConsolidation() {
    remember("e0", "Episode zero", MemoryType.EPISODIC.id(), T0, 1.0f, 0.0f, 0.0f);
    remember("e1", "Episode one", MemoryType.EPISODIC.id(), T0, 1.0f, 0.0f, 0.0f);
    rememberClaim(
        "c0", "Jordan", "preference", "Jordan prefers window seats.", T0, 1.0f, 0.0f, 0.0f);

    var stats =
        compaction.consolidateOlderThan(
            store,
            SCOPE,
            MemoryType.EPISODIC.id(),
            Duration.ofDays(30),
            2,
            SUMMARIZER,
            text -> new float[] {0.5f, 0.5f, 0.0f},
            NOW);

    assertThat(stats.consolidated()).isEqualTo(2);
    var claim = store.get(SCOPE, "c0").orElseThrow();
    assertThat(claim.validity().isValidAt(NOW)).isTrue();
    assertThat(claim.metadata().get(com.integrallis.memory.core.graph.ClaimGraph.SUBJECT_KEY))
        .isEqualTo("Jordan");
  }

  @Test
  void recentMemoriesAreNeverConsolidated() {
    for (var i = 0; i < 5; i++) {
      remember(
          "recent" + i,
          "Recent episode " + i,
          MemoryType.EPISODIC.id(),
          NOW.minus(Duration.ofDays(1)),
          1.0f,
          0.0f,
          0.0f);
    }

    var stats =
        compaction.consolidateOlderThan(
            store,
            SCOPE,
            MemoryType.EPISODIC.id(),
            Duration.ofDays(30),
            3,
            SUMMARIZER,
            text -> new float[] {0.5f, 0.5f, 0.0f},
            NOW);

    assertThat(stats.consolidated()).isZero();
  }

  @Test
  void aFailedSummarizerCostsNothing() {
    for (var i = 0; i < 5; i++) {
      remember("e" + i, "Episode " + i, MemoryType.EPISODIC.id(), T0, 1.0f, 0.0f, 0.0f);
    }
    Summarizer broken = (texts, instruction) -> "";

    var stats =
        compaction.consolidateOlderThan(
            store,
            SCOPE,
            MemoryType.EPISODIC.id(),
            Duration.ofDays(30),
            3,
            broken,
            text -> new float[] {0.5f, 0.5f, 0.0f},
            NOW);

    assertThat(stats.consolidated()).isZero();
    assertThat(store.get(SCOPE, "e0").orElseThrow().validity().isValidAt(NOW)).isTrue();
  }

  @Test
  void tooFewMemoriesToFoldIsRefused() {
    remember("e0", "Episode zero", MemoryType.EPISODIC.id(), T0, 1.0f, 0.0f, 0.0f);
    remember("e1", "Episode one", MemoryType.EPISODIC.id(), T0, 1.0f, 0.0f, 0.0f);

    var stats =
        compaction.consolidateOlderThan(
            store,
            SCOPE,
            MemoryType.EPISODIC.id(),
            Duration.ofDays(30),
            3,
            SUMMARIZER,
            text -> new float[] {0.5f, 0.5f, 0.0f},
            NOW);

    assertThat(stats.consolidated()).isZero();
  }

  @Test
  void aConsolidatedSegmentStillAnswersAsOfEarlierTimes() {
    for (var i = 0; i < 3; i++) {
      remember("e" + i, "Episode " + i, MemoryType.EPISODIC.id(), T0, 1.0f, 0.0f, 0.0f);
    }
    compaction.consolidateOlderThan(
        store,
        SCOPE,
        MemoryType.EPISODIC.id(),
        Duration.ofDays(30),
        3,
        SUMMARIZER,
        text -> new float[] {0.5f, 0.5f, 0.0f},
        NOW);

    // Bi-temporal time travel: as of before the fold, the originals were still believed.
    var asOfEarlier = MemoryFilter.any().asOf(T0.plus(Duration.ofDays(1)));
    var believedThen =
        store.recall(SCOPE, new float[] {1, 0, 0}, 10, asOfEarlier, T0.plus(Duration.ofDays(1)));

    assertThat(believedThen).extracting(MemoryRecord::id).contains("e0", "e1", "e2");
  }
}
