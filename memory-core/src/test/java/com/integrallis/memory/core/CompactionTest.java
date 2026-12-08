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
            .filter(record -> record.metadata().containsKey(Compaction.SUMMARY_KEY))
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

  /**
   * #277, owner decision ("episodic only + prompt"): consolidation folds episodic memories only. A
   * fact the system reasons from is never restated into a model-written summary and retired.
   */
  @Test
  void consolidatingATypeOtherThanEpisodicIsRefused() {
    remember("f0", "Jordan is allergic to peanuts.", T0, 1.0f, 0.0f, 0.0f);
    remember("f1", "Jordan's badge number is 4471.", T0, 0.0f, 1.0f, 0.0f);

    org.assertj.core.api.Assertions.assertThatThrownBy(
            () ->
                compaction.consolidateOlderThan(
                    store,
                    SCOPE,
                    MemoryType.SEMANTIC.id(),
                    Duration.ofDays(30),
                    2,
                    SUMMARIZER,
                    text -> new float[] {0.5f, 0.5f, 0.0f},
                    NOW))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("episodic");
    assertThat(store.get(SCOPE, "f0").orElseThrow().validity().isValidAt(NOW)).isTrue();
    assertThat(store.get(SCOPE, "f1").orElseThrow().validity().isValidAt(NOW)).isTrue();
  }

  /**
   * #277: the summariser is asked for an account of the episodes, not for a factual summary that
   * keeps "every name, date, number and stated preference" (which restated claims).
   */
  @Test
  void theSummariserIsAskedToRecountEpisodesNotToRestateFacts() {
    remember("e0", "Jordan and Sam met to plan the launch.", MemoryType.EPISODIC.id(), T0, 1, 0, 0);
    remember("e1", "The launch review ran long.", MemoryType.EPISODIC.id(), T0, 1, 0, 0);
    var instructions = new java.util.ArrayList<String>();

    compaction.consolidateOlderThan(
        store,
        SCOPE,
        MemoryType.EPISODIC.id(),
        Duration.ofDays(30),
        2,
        (texts, instruction) -> {
          instructions.add(instruction);
          return "Jordan and Sam planned the launch; the review ran long.";
        },
        text -> new float[] {0.5f, 0.5f, 0.0f},
        NOW);

    assertThat(instructions)
        .singleElement()
        .asString()
        .contains("episodes")
        .doesNotContain("stated preference")
        .doesNotContain("factual summary")
        // #511 review: names, dates and numbers kept exactly; a fact stated inside an episode is
        // recounted as what was said, not dropped (the episode is retired once folded).
        .contains("number")
        .contains("exactly")
        .contains("said");
  }

  /**
   * #277's test first: consolidating a segment that holds claims and facts beside its episodes
   * leaves every claim and fact current and retrievable as itself, and the summary cites only the
   * episodes it folded.
   */
  @Test
  void claimsAndFactsStayCurrentAndTheSummaryCitesOnlyEpisodes() {
    remember("e0", "Episode zero", MemoryType.EPISODIC.id(), T0, 1.0f, 0.0f, 0.0f);
    remember("e1", "Episode one", MemoryType.EPISODIC.id(), T0, 1.0f, 0.0f, 0.0f);
    remember("f0", "Jordan is allergic to peanuts.", T0, 0.0f, 1.0f, 0.0f);
    rememberClaim(
        "c0", "Jordan", "preference", "Jordan prefers window seats.", T0, 0.0f, 0.0f, 1.0f);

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
    for (var id : java.util.List.of("f0", "c0")) {
      assertThat(store.get(SCOPE, id).orElseThrow().validity().isValidAt(NOW)).as(id).isTrue();
    }
    assertThat(store.recall(SCOPE, new float[] {0, 1, 0}, 1, MemoryFilter.any(), NOW))
        .extracting(MemoryRecord::id)
        .containsExactly("f0");
    assertThat(store.recall(SCOPE, new float[] {0, 0, 1}, 1, MemoryFilter.any(), NOW))
        .extracting(MemoryRecord::id)
        .containsExactly("c0");
    var summary =
        store.records(SCOPE).stream()
            .filter(
                r ->
                    r.metadata()
                        .containsKey(com.integrallis.memory.api.model.Derivation.DERIVED_FROM_KEY))
            .findFirst()
            .orElseThrow();
    assertThat(
            java.util.Set.of(
                summary
                    .metadata()
                    .get(com.integrallis.memory.api.model.Derivation.DERIVED_FROM_KEY)
                    .split(",")))
        .containsExactlyInAnyOrder("e0", "e1");
  }

  /**
   * #277: an episode that carries a claim (subject, predicate and object) is not folded. The claims
   * here are episodic, so the type rule does not keep them out of the pass; only the claim rule
   * does. After the pass each claim is still current and recall returns it as itself, and the
   * summary's {@code derivedFrom} names only the plain episodes.
   */
  @Test
  void claimBearingEpisodesAreNotFoldedAndEachIsRecalledAsItself() {
    remember("e0", "Episode zero", MemoryType.EPISODIC.id(), T0, 1.0f, 0.0f, 0.0f);
    remember("e1", "Episode one", MemoryType.EPISODIC.id(), T0, 1.0f, 0.0f, 0.0f);
    remember("e2", "Episode two", MemoryType.EPISODIC.id(), T0, 1.0f, 0.0f, 0.0f);
    rememberEpisodicClaim(
        "c0", "Jordan", "preference", "Jordan said they prefer window seats.", 0.0f, 1.0f, 0.0f);
    rememberEpisodicClaim(
        "c1", "Jordan", "employer", "Jordan said they work at Initech.", 0.0f, 0.0f, 1.0f);

    var stats =
        compaction.consolidateOlderThan(
            store,
            SCOPE,
            MemoryType.EPISODIC.id(),
            Duration.ofDays(30),
            2,
            SUMMARIZER,
            text -> new float[] {0.5f, 0.0f, 0.5f},
            NOW);

    assertThat(stats.consolidated()).isEqualTo(3);
    var claims = Map.of("c0", new float[] {0, 1, 0}, "c1", new float[] {0, 0, 1});
    for (var claim : claims.entrySet()) {
      var stored = store.get(SCOPE, claim.getKey()).orElseThrow();
      assertThat(stored.validity().isValidAt(NOW)).as(claim.getKey()).isTrue();
      assertThat(store.recall(SCOPE, claim.getValue(), 1, MemoryFilter.any(), NOW))
          .as(claim.getKey())
          .singleElement()
          .satisfies(
              recalled -> {
                assertThat(recalled.id()).isEqualTo(claim.getKey());
                assertThat(recalled.content()).isEqualTo(stored.content());
                assertThat(recalled.metadata())
                    .containsEntry(
                        com.integrallis.memory.core.graph.ClaimGraph.SUBJECT_KEY, "Jordan");
              });
    }
    var summaries =
        store.records(SCOPE).stream()
            .filter(r -> r.metadata().containsKey(Compaction.DERIVED_FROM_KEY))
            .toList();
    assertThat(summaries).hasSize(1);
    assertThat(summaries.get(0).metadata().get(Compaction.DERIVED_FROM_KEY).split(","))
        .containsExactlyInAnyOrder("e0", "e1", "e2");
  }

  private void rememberEpisodicClaim(
      String id, String subject, String predicate, String object, float... vector) {
    store.remember(
        MemoryRecord.create(
            id,
            SCOPE,
            MemoryType.EPISODIC.id(),
            object,
            Map.of(
                com.integrallis.memory.core.graph.ClaimGraph.SUBJECT_KEY, subject,
                com.integrallis.memory.core.graph.ClaimGraph.PREDICATE_KEY, predicate,
                com.integrallis.memory.core.graph.ClaimGraph.OBJECT_KEY, object),
            T0),
        vector);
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
