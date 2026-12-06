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

import com.integrallis.memory.api.admission.AdmissionDecision;
import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.MemoryGovernor;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.inference.Summarizer;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * #276: an admission that changes what is current reaches the consolidation tier. The correction is
 * offered as a source, and a summary that condensed the reading it superseded is re-derived without
 * it, so no current summary keeps a value the store no longer holds.
 *
 * <p>The summariser is verbatim, so whatever reached the tier is visible in the summary text.
 */
class ConsolidationCorrectionTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "reader");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");

  /**
   * Feature hashing over words, so that distinct sentences sit well below the near-duplicate
   * threshold and only the near-duplicate test produces one (with a vector it supplies).
   */
  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var vector = new float[256];
          for (var word : text.toLowerCase(java.util.Locale.ROOT).split("[^a-z0-9]+")) {
            if (!word.isEmpty()) {
              vector[Math.floorMod(word.hashCode(), 256)] += 1;
            }
          }
          return vector;
        }

        @Override
        public int dimension() {
          return 256;
        }
      };

  private final AtomicInteger calls = new AtomicInteger();

  private final Summarizer verbatim =
      (texts, instruction) -> {
        calls.incrementAndGet();
        return String.join("\n", texts);
      };

  private final MemoryStore store =
      new MemoryStore(
          new InMemoryDocumentStore(),
          new BruteForceVectorIndex(256),
          new Bm25TextIndex(),
          RetrievalSettings.defaults());

  private final Consolidation tier = tier();

  private Consolidation tier() {
    return Consolidation.over(store, verbatim, EMBEDDER, SCOPE, 2, 2, "consolidation");
  }

  @AfterEach
  void tearDown() {
    store.close();
  }

  private AdmissionDecision claim(
      String id, String subject, String predicate, String content, Instant at) {
    return admit(
        MemoryRecord.create(
            id,
            SCOPE,
            MemoryType.SEMANTIC,
            content,
            Map.of("subject", subject, "predicate", predicate),
            at),
        EMBEDDER.embed(content),
        at);
  }

  private AdmissionDecision admit(MemoryRecord record, float[] embedding, Instant at) {
    return store.admit(
        record,
        embedding,
        AdmissionSettings.defaults(),
        MemoryGovernor.none(),
        at,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));
  }

  private List<MemoryRecord> currentSummaries() {
    return store.records(SCOPE).stream()
        .filter(r -> r.typeId().startsWith("summary."))
        .filter(r -> r.validity().isOpenValidity() && r.validity().isCurrentRecord())
        .toList();
  }

  private static Instant at(int seconds) {
    return T0.plusSeconds(seconds);
  }

  @Test
  void aCorrectionAfterTheClaimWasCondensedLeavesNoSummaryCarryingTheSupersededValue() {
    tier.onAdmission(claim("c1", "jordan", "employer", "Jordan works at Initech.", at(1)), at(1));
    tier.onAdmission(claim("c2", "maria", "residence", "Maria lives in Lisbon.", at(2)), at(2));
    // sum-s1 condensed c1 and c2 and now says Jordan works at Initech.
    var correction = claim("c3", "jordan", "employer", "Jordan works at Acme.", at(3));
    assertThat(correction).isInstanceOf(AdmissionDecision.Contradicts.class);
    tier.onAdmission(correction, at(3));
    tier.flush(at(4));

    var summaries = currentSummaries();
    assertThat(summaries)
        .extracting(MemoryRecord::typeId)
        .contains(Consolidation.SECTION_TYPE, Consolidation.ARC_TYPE, Consolidation.GLOBAL_TYPE);
    assertThat(summaries)
        .as("current summaries after the correction")
        .allSatisfy(summary -> assertThat(summary.content()).doesNotContain("Initech"));
    var global = store.get(SCOPE, tier.globalSummaryId()).orElseThrow();
    assertThat(global.content()).contains("Jordan works at Acme.", "Maria lives in Lisbon.");
  }

  @Test
  void theSummaryThatCondensedTheSupersededClaimIsRetiredNotOverwritten() {
    tier.onAdmission(claim("c1", "jordan", "employer", "Jordan works at Initech.", at(1)), at(1));
    tier.onAdmission(claim("c2", "maria", "residence", "Maria lives in Lisbon.", at(2)), at(2));
    var stale = store.get(SCOPE, "sum-s1").orElseThrow();
    tier.onAdmission(claim("c3", "jordan", "employer", "Jordan works at Acme.", at(3)), at(3));

    var retired = store.get(SCOPE, "sum-s1").orElseThrow();
    assertThat(retired.content()).isEqualTo(stale.content());
    assertThat(retired.validity().isOpenValidity()).isFalse();
    var replacement =
        currentSummaries().stream()
            .filter(r -> r.typeId().equals(Consolidation.SECTION_TYPE))
            .filter(r -> r.metadata().get(Consolidation.DERIVED_FROM_KEY).contains("c2"))
            .findFirst()
            .orElseThrow();
    assertThat(replacement.metadata()).containsEntry(Consolidation.DERIVED_FROM_KEY, "c2");
  }

  @Test
  void aCorrectionOfAClaimStillPendingRemovesItBeforeAnySummaryIsWritten() {
    tier.onAdmission(claim("c1", "jordan", "employer", "Jordan works at Initech.", at(1)), at(1));
    tier.onAdmission(claim("c2", "jordan", "employer", "Jordan works at Acme.", at(2)), at(2));
    tier.flush(at(3));

    assertThat(currentSummaries())
        .isNotEmpty()
        .allSatisfy(summary -> assertThat(summary.content()).doesNotContain("Initech"));
    assertThat(store.get(SCOPE, "sum-s1").orElseThrow().metadata())
        .containsEntry(Consolidation.DERIVED_FROM_KEY, "c2");
  }

  @Test
  void anEarlierClaimArrivingLateIsHistoryAndNeverReachesTheTier() {
    tier.onAdmission(claim("c1", "jordan", "employer", "Jordan works at Acme.", at(10)), at(10));
    // True from an earlier instant, so admission bounds it as history; Acme stays current.
    var late = claim("c0", "jordan", "employer", "Jordan works at Initech.", at(1));
    assertThat(late).isInstanceOf(AdmissionDecision.Contradicts.class);
    tier.onAdmission(late, at(10));
    tier.flush(at(11));

    assertThat(currentSummaries())
        .isNotEmpty()
        .allSatisfy(
            summary ->
                assertThat(summary.content())
                    .doesNotContain("Initech")
                    .contains("Jordan works at Acme."));
  }

  @Test
  void aNearDuplicateIsWrittenUnderItsOwnIdAndReachesTheTier() {
    var vector = new float[256];
    vector[3] = 1;
    tier.onAdmission(
        admit(
            MemoryRecord.create(
                "n1", SCOPE, MemoryType.SEMANTIC, "Sam likes green tea.", Map.of(), at(1)),
            vector,
            at(1)),
        at(1));
    var near =
        admit(
            MemoryRecord.create(
                "n2", SCOPE, MemoryType.SEMANTIC, "Sam really likes green tea.", Map.of(), at(2)),
            vector,
            at(2));
    assertThat(near).isInstanceOf(AdmissionDecision.NearDuplicate.class);
    tier.onAdmission(near, at(2));

    assertThat(store.get(SCOPE, "sum-s1").orElseThrow().metadata())
        .containsEntry(Consolidation.DERIVED_FROM_KEY, "n1,n2");
  }

  @Test
  void aCorrectionUnderAnArcReDerivesTheArcAndTheGlobal() {
    // Four sources: two sections, one arc, one global, all condensing Initech.
    tier.onAdmission(claim("c1", "jordan", "employer", "Jordan works at Initech.", at(1)), at(1));
    tier.onAdmission(claim("c2", "maria", "residence", "Maria lives in Lisbon.", at(2)), at(2));
    tier.onAdmission(claim("c3", "ana", "residence", "Ana lives in Porto.", at(3)), at(3));
    tier.onAdmission(claim("c4", "rui", "residence", "Rui lives in Braga.", at(4)), at(4));
    var staleGlobal = tier.globalSummaryId();
    assertThat(store.get(SCOPE, staleGlobal).orElseThrow().content()).contains("Initech");

    tier.onAdmission(claim("c5", "jordan", "employer", "Jordan works at Acme.", at(5)), at(5));

    assertThat(tier.globalSummaryId()).isNotEqualTo(staleGlobal);
    assertThat(store.get(SCOPE, staleGlobal).orElseThrow().validity().isOpenValidity()).isFalse();
    assertThat(currentSummaries())
        .allSatisfy(summary -> assertThat(summary.content()).doesNotContain("Initech"));
    // The correction itself is pending, and reaches the summaries at the next boundary.
    tier.flush(at(6));
    assertThat(store.get(SCOPE, tier.globalSummaryId()).orElseThrow().content())
        .contains("Jordan works at Acme.", "Maria lives in Lisbon.", "Rui lives in Braga.");
  }

  @Test
  void aTierRebuiltAfterACorrectionDoesNotResurrectWhatTheCorrectionRetired() {
    tier.onAdmission(claim("c1", "jordan", "employer", "Jordan works at Initech.", at(1)), at(1));
    tier.onAdmission(claim("c2", "maria", "residence", "Maria lives in Lisbon.", at(2)), at(2));
    tier.onAdmission(claim("c3", "jordan", "employer", "Jordan works at Acme.", at(3)), at(3));

    var rebuilt = tier();
    rebuilt.flush(at(4));

    assertThat(currentSummaries())
        .isNotEmpty()
        .allSatisfy(summary -> assertThat(summary.content()).doesNotContain("Initech"));
    var named = new HashMap<String, Integer>();
    currentSummaries().stream()
        .filter(r -> r.typeId().equals(Consolidation.SECTION_TYPE))
        .flatMap(r -> List.of(r.metadata().get(Consolidation.DERIVED_FROM_KEY).split(",")).stream())
        .forEach(id -> named.merge(id, 1, Integer::sum));
    assertThat(named).containsOnlyKeys("c2", "c3").containsValues(1);
  }

  /**
   * Under {@code off}, set explicitly, the store does nothing to a summary whose source a
   * correction retired (#267), and the tier still re-derives it: the policy never lets a current
   * summary keep the superseded value.
   */
  @Test
  void underTheOffPolicyACorrectionStillLeavesNoSummaryCarryingTheSupersededValue() {
    store.derivedSourcePolicy(com.integrallis.memory.api.model.DerivedSourcePolicy.OFF);
    tier.onAdmission(claim("c1", "jordan", "employer", "Jordan works at Initech.", at(1)), at(1));
    tier.onAdmission(claim("c2", "maria", "residence", "Maria lives in Lisbon.", at(2)), at(2));
    var correction = claim("c3", "jordan", "employer", "Jordan works at Acme.", at(3));
    assertThat(correction).isInstanceOf(AdmissionDecision.Contradicts.class);
    tier.onAdmission(correction, at(3));
    tier.flush(at(4));

    assertThat(store.derivedSourcePolicy())
        .isEqualTo(com.integrallis.memory.api.model.DerivedSourcePolicy.OFF);
    assertThat(store.get(SCOPE, "sum-s1").orElseThrow().metadata())
        .doesNotContainKey(com.integrallis.memory.api.model.Derivation.STALE_SOURCE_KEY);
    assertThat(currentSummaries())
        .isNotEmpty()
        .allSatisfy(summary -> assertThat(summary.content()).doesNotContain("Initech"));
    assertThat(store.get(SCOPE, tier.globalSummaryId()).orElseThrow().content())
        .contains("Jordan works at Acme.", "Maria lives in Lisbon.");
  }

  /**
   * Under {@code flag} the store marks the section that condensed the superseded claim (#267); the
   * tier then replaces it, so nothing current carries the value or the mark, and every open
   * stale-source item names a version that is already closed.
   */
  @Test
  void underTheFlagPolicyTheFlaggedSummaryIsTheOneReplaced() {
    store.derivedSourcePolicy(com.integrallis.memory.api.model.DerivedSourcePolicy.FLAG);
    tier.onAdmission(claim("c1", "jordan", "employer", "Jordan works at Initech.", at(1)), at(1));
    tier.onAdmission(claim("c2", "maria", "residence", "Maria lives in Lisbon.", at(2)), at(2));
    tier.onAdmission(claim("c3", "jordan", "employer", "Jordan works at Acme.", at(3)), at(3));
    tier.flush(at(4));

    assertThat(store.get(SCOPE, "sum-s1").orElseThrow().metadata())
        .containsKey(com.integrallis.memory.api.model.Derivation.STALE_SOURCE_KEY);
    assertThat(currentSummaries())
        .isNotEmpty()
        .allSatisfy(
            summary -> {
              assertThat(summary.content()).doesNotContain("Initech");
              assertThat(summary.metadata())
                  .doesNotContainKey(com.integrallis.memory.api.model.Derivation.STALE_SOURCE_KEY);
            });
    var current = currentSummaries().stream().map(MemoryRecord::id).toList();
    assertThat(store.reviewItems(SCOPE, com.integrallis.memory.api.review.ReviewItem.Status.OPEN))
        .extracting(com.integrallis.memory.api.review.ReviewItem::candidateId)
        .doesNotContainAnyElementsOf(current);
  }

  /**
   * Under {@code retire-exclusive} the store closes a summary whose sources are all retired, with
   * SOURCE_RETIRED (#267); the tier drops it without a second claim, and re-derives nothing for it.
   */
  @Test
  void underRetireExclusiveASummaryTheStoreRetiredIsDroppedNotRetiredAgain() {
    store.derivedSourcePolicy(
        com.integrallis.memory.api.model.DerivedSourcePolicy.RETIRE_EXCLUSIVE);
    tier.onAdmission(claim("c1", "jordan", "employer", "Jordan works at Initech.", at(1)), at(1));
    tier.onAdmission(claim("c2", "jordan", "residence", "Jordan lives in Lisbon.", at(2)), at(2));
    var before = calls.get();
    tier.onAdmission(claim("c3", "jordan", "employer", "Jordan works at Acme.", at(3)), at(3));
    // sum-s1 was shared (c2 is live): re-derived from c2 alone.
    var shared = store.get(SCOPE, "sum-s1").orElseThrow();
    assertThat(shared.validity().isOpenValidity()).isFalse();
    tier.onAdmission(claim("c4", "jordan", "residence", "Jordan lives in Porto.", at(4)), at(4));
    tier.flush(at(5));

    var replacement =
        store.records(SCOPE).stream()
            .filter(r -> r.typeId().equals(Consolidation.SECTION_TYPE))
            .filter(r -> "c2".equals(r.metadata().get(Consolidation.DERIVED_FROM_KEY)))
            .findFirst()
            .orElseThrow();
    // Exclusive once c2 was superseded too: closed by the store, once.
    assertThat(replacement.validity().invalidations())
        .singleElement()
        .satisfies(
            claim ->
                assertThat(claim.reason())
                    .isEqualTo(
                        com.integrallis.memory.api.temporal.InvalidationReason.SOURCE_RETIRED));
    assertThat(currentSummaries())
        .isNotEmpty()
        .allSatisfy(
            summary ->
                assertThat(summary.content())
                    .doesNotContain("Initech")
                    .doesNotContain("Lisbon")
                    .contains("Jordan works at Acme.", "Jordan lives in Porto."));
    assertThat(calls.get()).isGreaterThan(before);
  }

  /**
   * A correction finds the section that condensed the superseded claim by index, not by reading
   * every section's derivation trail: the scan made MemoryAgentBench's 262k context (2,300
   * sections, 5,300 corrections) run past an hour (#276).
   */
  @Test
  void aCorrectionReadsTheSectionsItChangesNotEverySection() {
    var sectionReads = new AtomicInteger();
    var counting =
        new Consolidation.Backend() {
          @Override
          public java.util.Optional<MemoryRecord> get(String id) {
            if (id.startsWith("sum-s")) {
              sectionReads.incrementAndGet();
            }
            return store.get(SCOPE, id);
          }

          @Override
          public long erasureEpoch() {
            return store.erasureEpoch(SCOPE);
          }

          @Override
          public String admit(MemoryRecord record, long readEpoch) {
            store.requireEpoch(SCOPE, readEpoch);
            var decision = admit(record, EMBEDDER.embed(record.content()));
            return decision instanceof AdmissionDecision.ExactDuplicate duplicate
                ? duplicate.existingId()
                : record.id();
          }

          private AdmissionDecision admit(MemoryRecord record, float[] embedding) {
            return store.admit(
                record,
                embedding,
                AdmissionSettings.defaults(),
                MemoryGovernor.none(),
                record.validity().recordedAt(),
                com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                    "test: writes the engine directly"));
          }

          @Override
          public void invalidate(
              String id, com.integrallis.memory.api.temporal.InvalidationClaim claim) {
            store.invalidate(SCOPE, id, claim);
          }

          @Override
          public List<MemoryRecord> records() {
            return store.records(SCOPE);
          }
        };
    var indexed = new Consolidation(counting, verbatim, SCOPE, 2, 2, "consolidation");
    indexed.onAdmission(
        claim("c0", "jordan", "employer", "Jordan works at Initech.", at(1)), at(1));
    for (var i = 1; i < 200; i++) {
      indexed.onAdmission(
          claim(
              "c" + i,
              "person" + i,
              "residence",
              "Person " + i + " lives in town " + i + ".",
              at(1 + i)),
          at(1 + i));
    }
    sectionReads.set(0);
    indexed.onAdmission(
        claim("c999", "jordan", "employer", "Jordan works at Acme.", at(500)), at(500));

    assertThat(sectionReads.get())
        .as("section reads for one correction over 100 sections")
        .isLessThan(20);
    assertThat(currentSummaries())
        .allSatisfy(summary -> assertThat(summary.content()).doesNotContain("Initech"));
  }

  @Test
  void aDecisionThatChangesNothingCurrentCostsNoSummariserCall() {
    tier.onAdmission(claim("c1", "jordan", "employer", "Jordan works at Initech.", at(1)), at(1));
    tier.onAdmission(claim("c2", "maria", "residence", "Maria lives in Lisbon.", at(2)), at(2));
    var before = calls.get();
    var duplicate = claim("c9", "jordan", "employer", "Jordan works at Initech.", at(3));
    assertThat(duplicate).isInstanceOf(AdmissionDecision.ExactDuplicate.class);
    assertThat(tier.onAdmission(duplicate, at(3))).isEmpty();
    assertThat(calls.get()).isEqualTo(before);
  }

  /**
   * #561: a host that offers what was admitted after the write (the server, after a promotion
   * admitted several records) may build the tier over records it is then offered. They still
   * complete a section at their own offer, and a record a section already condenses is not
   * condensed again when its offer arrives.
   */
  @Test
  void aTierBuiltOverRecordsItIsThenOfferedCondensesEachOnce() {
    var first = claim("c1", "jordan", "employer", "Jordan works at Initech.", at(1));
    var second = claim("c2", "maria", "residence", "Maria lives in Lisbon.", at(2));
    var late = tier();

    assertThat(late.onAdmission(first, at(3))).hasSize(1);
    assertThat(late.onAdmission(second, at(3))).isEmpty();
    assertThat(currentSummaries())
        .singleElement()
        .satisfies(
            section ->
                assertThat(section.content())
                    .containsOnlyOnce("Jordan works at Initech.")
                    .containsOnlyOnce("Maria lives in Lisbon."));
  }

  /**
   * Review of #565: a tier built over a backlog larger than the section size condenses it in
   * sections of that size, never one section of the whole backlog; the remainder stays pending.
   */
  @Test
  void aBacklogIsCondensedInSectionsOfTheSectionSize() {
    var first = claim("c1", "jordan", "employer", "Jordan works at Initech.", at(1));
    claim("c2", "maria", "residence", "Maria lives in Lisbon.", at(2));
    claim("c3", "ana", "residence", "Ana lives in Porto.", at(3));
    claim("c4", "rui", "residence", "Rui lives in Braga.", at(4));
    claim("c5", "eva", "residence", "Eva lives in Faro.", at(5));
    var late = Consolidation.over(store, verbatim, EMBEDDER, SCOPE, 2, 50, "consolidation");

    late.onAdmission(first, at(6));

    assertThat(currentSummaries())
        .hasSize(2)
        .allSatisfy(section -> assertThat(section.content().split("\n")).hasSize(2));
  }

  /**
   * Review of #565: a pending source that stopped being current before its section was derived
   * (retired by a path the tier was not told of) is not condensed.
   */
  @Test
  void aSectionLeavesOutAPendingSourceThatIsNoLongerCurrent() {
    tier.onAdmission(claim("c1", "jordan", "employer", "Jordan works at Initech.", at(1)), at(1));
    store.invalidate(
        SCOPE,
        "c1",
        com.integrallis.memory.api.temporal.InvalidationClaim.of(
            at(2),
            com.integrallis.memory.api.temporal.InvalidationReason.RETRACTED,
            "test",
            at(2)));
    tier.onAdmission(claim("c2", "maria", "residence", "Maria lives in Lisbon.", at(3)), at(3));
    tier.onAdmission(claim("c3", "ana", "residence", "Ana lives in Porto.", at(4)), at(4));

    assertThat(currentSummaries())
        .singleElement()
        .satisfies(
            section ->
                assertThat(section.content())
                    .doesNotContain("Initech")
                    .contains("Lisbon", "Porto"));
  }

  private AdmissionDecision episode(String id, String content, Instant at) {
    return admit(
        MemoryRecord.create(id, SCOPE, MemoryType.EPISODIC, content, Map.of(), at),
        EMBEDDER.embed(content),
        at);
  }

  /**
   * #567, under the duplicate-merge stand-in rule (#532): a copy deduplication retires leaves the
   * tier, and its survivor, which the tier did not hold, is offered in its place, so the content
   * the copy carried is still condensed, once. Here the survivor reached the store without being
   * offered to the tier, as a record written by a path the tier does not hear would.
   */
  @Test
  void aMergedCopysSurvivorTheTierNeverHeldStandsInForIt() {
    episode("e1", "I moved to Lisbon last spring.", at(1));
    var copy = episode("e2", "I moved to Lisbon, last spring!", at(2));
    assertThat(copy).isInstanceOf(AdmissionDecision.NearDuplicate.class);
    tier.onAdmission(copy, at(2));
    tier.onAdmission(episode("e3", "I bought a red bike for commuting.", at(3)), at(3));
    var retired = new java.util.ArrayList<String>();
    new com.integrallis.memory.core.Compaction("curation")
        .deduplicate(store, SCOPE, 0.95, at(4), retired::add);
    assertThat(retired).containsExactly("e2");

    tier.onSourcesRetired(retired, at(5));
    tier.onAdmission(episode("e4", "I play chess on Fridays.", at(6)), at(6));

    var condensed =
        currentSummaries().stream()
            .filter(r -> r.typeId().equals(Consolidation.SECTION_TYPE))
            .flatMap(
                r -> List.of(r.metadata().get(Consolidation.DERIVED_FROM_KEY).split(",")).stream())
            .toList();
    assertThat(condensed)
        .as("sources of the current sections")
        .containsExactlyInAnyOrder("e1", "e3", "e4");
  }
}
