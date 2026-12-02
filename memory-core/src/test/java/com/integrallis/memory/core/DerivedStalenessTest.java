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

import com.integrallis.memory.api.admission.AdmissionJournal;
import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.WritePolicies;
import com.integrallis.memory.api.admission.WritePolicy;
import com.integrallis.memory.api.model.Derivation;
import com.integrallis.memory.api.model.DerivedSourcePolicy;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.api.review.ReviewItem;
import com.integrallis.memory.api.review.ReviewResolution;
import com.integrallis.memory.api.temporal.InvalidationClaim;
import com.integrallis.memory.api.temporal.InvalidationReason;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * #267: a derived memory (summary, section, arc, global, trunk) does not stay silently current
 * after its sources are retired. Under {@code flag} it stays current, is marked {@code staleSource}
 * and a review item is raised; under {@code retire-exclusive} it is retired with {@code
 * SOURCE_RETIRED} once every source is gone and flagged while some remain; under {@code off}
 * nothing changes. Erasure takes derived memories with it whatever the policy. Every effect goes
 * through the journalled, policy-checked paths.
 */
class DerivedStalenessTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");
  private static final Instant T1 = Instant.parse("2026-02-01T00:00:00Z");

  private final InMemoryDocumentStore documents = new InMemoryDocumentStore();
  private final List<AdmissionJournal.Entry> lines = new ArrayList<>();
  private MemoryStore store;

  @BeforeEach
  void setUp() {
    store = open();
    store.admissionJournal(AdmissionJournal.inMemory(lines));
    remember("a", "Jordan's locker code is 4471.", Map.of());
    remember("b", "Jordan parks on level 3.", Map.of());
    remember("c", "Jordan likes oolong tea.", Map.of());
    // s cites a and b (shared); t cites only a (exclusive); u cites nothing.
    remember("s", "Locker code 4471; parks on level 3.", derivedFrom("a,b"));
    remember("t", "Jordan's locker code is 4471 (summary).", derivedFrom("a"));
    remember("u", "An unrelated note.", Map.of());
    lines.clear();
  }

  @AfterEach
  void tearDown() {
    store.close();
  }

  private MemoryStore open() {
    return new MemoryStore(
        documents, new BruteForceVectorIndex(3), null, RetrievalSettings.defaults().semanticOnly());
  }

  private static Map<String, String> derivedFrom(String ids) {
    return Map.of(Derivation.DERIVED_FROM_KEY, ids);
  }

  private void remember(String id, String content, Map<String, String> meta) {
    store.remember(
        MemoryRecord.create(id, SCOPE, MemoryType.EPISODIC.id(), content, meta, T0),
        new float[] {1, 0, 0});
  }

  private void forget(String id) {
    store.retireSelected(
        SCOPE,
        id,
        InvalidationClaim.of(T1, InvalidationReason.FORGOTTEN, "jordan", T1)
            .withProvenance("forget-test"),
        "forgotten by forget-test",
        WriteAuthority.HUMAN);
  }

  private MemoryRecord record(String id) {
    return store.get(SCOPE, id).orElseThrow();
  }

  private boolean current(String id) {
    var record = record(id);
    return record.validity().isOpenValidity() && record.validity().isCurrentRecord();
  }

  private List<ReviewItem> staleItems() {
    return store.reviewItems(SCOPE, ReviewItem.Status.OPEN).stream()
        .filter(item -> item.kind() == ReviewItem.Kind.STALE_SOURCE)
        .toList();
  }

  private List<AdmissionJournal.Entry> linesOf(AdmissionJournal.Outcome outcome, String id) {
    return lines.stream()
        .filter(line -> line.outcome() == outcome && line.recordId().equals(id))
        .toList();
  }

  private List<String> recalled() {
    return store
        .recall(SCOPE, new float[] {1, 0, 0}, 10, MemoryFilter.any(), T1.plusSeconds(1))
        .stream()
        .map(MemoryRecord::id)
        .toList();
  }

  // --- forget ---------------------------------------------------------------

  @Test
  void forgettingTheOnlySourceRetiresTheDerivedRecordUnderRetireExclusive() {
    store.derivedSourcePolicy(DerivedSourcePolicy.RETIRE_EXCLUSIVE);

    forget("a");

    assertThat(current("t")).isFalse();
    assertThat(record("t").validity().invalidations())
        .singleElement()
        .satisfies(
            claim -> assertThat(claim.reason()).isEqualTo(InvalidationReason.SOURCE_RETIRED));
    assertThat(linesOf(AdmissionJournal.Outcome.RETIRED, "t"))
        .singleElement()
        .satisfies(line -> assertThat(line.detail()).contains("a").contains("SOURCE_RETIRED"));
    assertThat(recalled()).doesNotContain("t");
  }

  @Test
  void oneOfTwoSourcesRetiredFlagsTheSharedSummaryUntilTheSecondGoes() {
    store.derivedSourcePolicy(DerivedSourcePolicy.RETIRE_EXCLUSIVE);

    forget("a");

    assertThat(current("s")).as("b still supports it").isTrue();
    assertThat(record("s").metadata()).containsEntry(Derivation.STALE_SOURCE_KEY, "a");
    assertThat(staleItems())
        .filteredOn(item -> item.candidateId().equals("s"))
        .singleElement()
        .satisfies(item -> assertThat(item.derivedFrom()).containsExactly("a", "b"));
    assertThat(linesOf(AdmissionJournal.Outcome.STALE_SOURCE, "s"))
        .singleElement()
        .satisfies(line -> assertThat(line.otherId()).contains("a"));

    forget("b");

    assertThat(current("s")).isFalse();
    assertThat(record("s").validity().invalidations())
        .extracting(InvalidationClaim::reason)
        .containsExactly(InvalidationReason.SOURCE_RETIRED);
    assertThat(staleItems())
        .as("the retired record's item is closed, not left in the queue")
        .filteredOn(item -> item.candidateId().equals("s"))
        .isEmpty();
    assertThat(store.reviewItems(SCOPE, ReviewItem.Status.RESOLVED))
        .filteredOn(item -> item.candidateId().equals("s"))
        .singleElement()
        .satisfies(
            item ->
                assertThat(item.resolution().orElseThrow().action())
                    .isEqualTo(ReviewResolution.Action.DISMISS));
  }

  @Test
  void underFlagEveryDerivedRecordStaysCurrentAndIsMarked() {
    store.derivedSourcePolicy(DerivedSourcePolicy.FLAG);

    forget("a");

    assertThat(current("s")).isTrue();
    assertThat(current("t")).isTrue();
    assertThat(record("t").metadata()).containsEntry(Derivation.STALE_SOURCE_KEY, "a");
    assertThat(staleItems())
        .extracting(ReviewItem::candidateId)
        .containsExactlyInAnyOrder("s", "t");
  }

  @Test
  void underOffNothingChanges() {
    store.derivedSourcePolicy(DerivedSourcePolicy.OFF);

    forget("a");

    assertThat(current("s")).isTrue();
    assertThat(current("t")).isTrue();
    assertThat(record("t").metadata()).doesNotContainKey(Derivation.STALE_SOURCE_KEY);
    assertThat(staleItems()).isEmpty();
    assertThat(lines).allMatch(line -> line.recordId().equals("a"));
  }

  @Test
  void theDefaultIsOff() {
    assertThat(store.derivedSourcePolicy()).isEqualTo(DerivedSourcePolicy.OFF);
  }

  // --- the other ways a source is retired ----------------------------------

  @Test
  void supersedingASourceRetiresItsExclusiveSummaryAndFlagsTheSharedOne() {
    store.derivedSourcePolicy(DerivedSourcePolicy.RETIRE_EXCLUSIVE);
    var replacement =
        MemoryRecord.create(
            "a2", SCOPE, MemoryType.EPISODIC.id(), "Code is now 9012.", Map.of(), T1);

    store.supersede(
        SCOPE,
        "a",
        record("a").contentHash(),
        replacement,
        new float[] {0, 1, 0},
        AdmissionSettings.defaults(),
        decision -> {},
        T1,
        "jordan");

    assertThat(current("a")).isFalse();
    assertThat(current("t")).isFalse();
    assertThat(current("s")).isTrue();
    assertThat(record("s").metadata()).containsEntry(Derivation.STALE_SOURCE_KEY, "a");
  }

  @Test
  void aContradictionThatClosesASourceCascades() {
    store.derivedSourcePolicy(DerivedSourcePolicy.RETIRE_EXCLUSIVE);
    store.remember(
        MemoryRecord.create(
            "claim",
            SCOPE,
            MemoryType.SEMANTIC.id(),
            "Jordan works at Initech.",
            Map.of("subject", "jordan", "predicate", "employer"),
            T0),
        new float[] {0, 0, 1});
    remember("claim-summary", "Jordan works at Initech (summary).", derivedFrom("claim"));

    store.admit(
        MemoryRecord.create(
            "correction",
            SCOPE,
            MemoryType.SEMANTIC.id(),
            "Jordan works at Globex.",
            Map.of("subject", "jordan", "predicate", "employer"),
            T1),
        new float[] {0, 0.5f, 0.5f},
        AdmissionSettings.defaults(),
        decision -> {},
        T1);

    assertThat(current("claim")).isFalse();
    assertThat(current("claim-summary")).isFalse();
  }

  @Test
  void anExplicitRetractionCascades() {
    store.derivedSourcePolicy(DerivedSourcePolicy.RETIRE_EXCLUSIVE);

    store.invalidate(
        SCOPE, "a", record("a").contentHash(), InvalidationReason.RETRACTED, "jordan", T1);

    assertThat(current("t")).isFalse();
  }

  @Test
  void expiryDoesNotCascadeBecauseASummaryExistsToOutliveItsEpisodes() {
    store.derivedSourcePolicy(DerivedSourcePolicy.RETIRE_EXCLUSIVE);

    store.invalidate(SCOPE, "a", InvalidationClaim.of(T1, InvalidationReason.EXPIRED, "ttl", T1));

    assertThat(current("t")).isTrue();
    assertThat(record("t").metadata()).doesNotContainKey(Derivation.STALE_SOURCE_KEY);
    assertThat(staleItems()).isEmpty();
  }

  @Test
  void aRetiredSummaryRetiresTheArcBuiltOnlyFromIt() {
    store.derivedSourcePolicy(DerivedSourcePolicy.RETIRE_EXCLUSIVE);
    remember("arc", "Arc over t.", derivedFrom("t"));
    remember("arc2", "Arc over t and c.", derivedFrom("t,c"));

    forget("a");

    assertThat(current("t")).isFalse();
    assertThat(current("arc")).isFalse();
    assertThat(current("arc2")).isTrue();
    assertThat(record("arc2").metadata()).containsEntry(Derivation.STALE_SOURCE_KEY, "t");
  }

  @Test
  void aFlaggedSummaryFlagsTheArcBuiltOnIt() {
    store.derivedSourcePolicy(DerivedSourcePolicy.FLAG);
    remember("arc", "Arc over s.", derivedFrom("s"));

    forget("a");

    assertThat(current("arc")).isTrue();
    assertThat(record("arc").metadata()).containsEntry(Derivation.STALE_SOURCE_KEY, "a");
  }

  @Test
  void compactionDoesNotRetireTheSummaryItFoldsItsSourcesInto() {
    store.derivedSourcePolicy(DerivedSourcePolicy.RETIRE_EXCLUSIVE);
    var old = MemoryScope.of("acme", "riley");
    for (var i = 0; i < 3; i++) {
      store.remember(
          MemoryRecord.create("e" + i, old, MemoryType.EPISODIC.id(), "Standup " + i, Map.of(), T0),
          new float[] {1, 0, 0});
    }

    var stats =
        new Compaction("curation")
            .consolidateOlderThan(
                store,
                old,
                MemoryType.EPISODIC.id(),
                Duration.ofDays(1),
                3,
                (texts, instruction) -> String.join(" ", texts),
                text -> new float[] {1, 0, 0},
                T1);

    assertThat(stats.consolidated()).isEqualTo(3);
    var summary =
        store.records(old).stream()
            .filter(r -> r.id().startsWith("consolidated-"))
            .findFirst()
            .orElseThrow();
    assertThat(summary.validity().isOpenValidity()).isTrue();
    assertThat(summary.metadata()).doesNotContainKey(Derivation.STALE_SOURCE_KEY);
  }

  // --- policy, review, restart --------------------------------------------

  @Test
  void aPolicyThatForbidsConsolidationFromRetiringFlagsInsteadAndJournalsTheRefusal() {
    store.derivedSourcePolicy(DerivedSourcePolicy.RETIRE_EXCLUSIVE);
    store.writePolicies(WritePolicies.of(WritePolicy.of("ALL", "HUMAN"), Map.of()));

    forget("a");

    assertThat(current("t")).isTrue();
    assertThat(record("t").metadata()).containsEntry(Derivation.STALE_SOURCE_KEY, "a");
    assertThat(linesOf(AdmissionJournal.Outcome.REFUSED, "t"))
        .singleElement()
        .satisfies(
            line -> {
              assertThat(line.authority()).contains(WriteAuthority.CONSOLIDATION);
              assertThat(line.detail()).contains("CONSOLIDATION");
            });
  }

  @Test
  void acceptingAStaleItemClearsTheMarkAndDismissingItRetiresTheRecord() {
    store.derivedSourcePolicy(DerivedSourcePolicy.FLAG);
    forget("a");
    var items = new HashMap<String, ReviewItem>();
    staleItems().forEach(item -> items.put(item.candidateId(), item));

    store.resolve(
        SCOPE,
        items.get("s").id(),
        ReviewResolution.Action.ACCEPT_CANDIDATE,
        "jordan",
        WriteAuthority.HUMAN,
        "b still holds",
        T1);
    store.resolve(
        SCOPE,
        items.get("t").id(),
        ReviewResolution.Action.DISMISS,
        "jordan",
        WriteAuthority.HUMAN,
        "nothing left",
        T1);

    assertThat(current("s")).isTrue();
    assertThat(record("s").metadata()).doesNotContainKey(Derivation.STALE_SOURCE_KEY);
    assertThat(current("t")).isFalse();
  }

  @Test
  void theSourceIndexIsRebuiltOnReindexAfterARestart() {
    // A second engine over the same documents, as a restarted process has: its lookups start
    // empty. The first is not closed, since closing it would close the shared document store.
    store = open();
    store.reindex(List.of(SCOPE), text -> new float[] {1, 0, 0});
    store.derivedSourcePolicy(DerivedSourcePolicy.RETIRE_EXCLUSIVE);

    forget("a");

    assertThat(current("t")).isFalse();
  }

  @Test
  void noCascadeForARecordNothingIsDerivedFrom() {
    store.derivedSourcePolicy(DerivedSourcePolicy.RETIRE_EXCLUSIVE);

    forget("c");
    forget("u");

    assertThat(current("s")).isTrue();
    assertThat(current("t")).isTrue();
    assertThat(record("s").metadata()).doesNotContainKey(Derivation.STALE_SOURCE_KEY);
    assertThat(staleItems()).isEmpty();
    assertThat(lines).extracting(AdmissionJournal.Entry::recordId).containsOnly("c", "u");
  }

  @Test
  void thePreviewHelperListsWhatAForgetWouldTouch() {
    store.derivedSourcePolicy(DerivedSourcePolicy.RETIRE_EXCLUSIVE);
    remember("arc", "Arc over t.", derivedFrom("t"));

    assertThat(store.derivedAffectedBy(SCOPE, List.of("a")))
        .containsExactlyInAnyOrder("s", "t", "arc");
    assertThat(store.derivedAffectedBy(SCOPE, List.of("c"))).isEmpty();

    store.derivedSourcePolicy(DerivedSourcePolicy.OFF);
    assertThat(store.derivedAffectedBy(SCOPE, List.of("a"))).isEmpty();
  }

  // --- erasure ----------------------------------------------------------------

  @Test
  void deletingASourceOutrightDeletesEverySummaryThatRestatesItWhateverThePolicy() {
    store.derivedSourcePolicy(DerivedSourcePolicy.OFF);
    remember("arc", "Arc over s: locker code 4471.", derivedFrom("s"));

    assertThat(store.forget(SCOPE, "a")).isTrue();

    assertThat(store.get(SCOPE, "a")).isEmpty();
    assertThat(store.get(SCOPE, "s")).as("shared, but it restates a").isEmpty();
    assertThat(store.get(SCOPE, "t")).isEmpty();
    assertThat(store.get(SCOPE, "arc")).isEmpty();
    assertThat(store.get(SCOPE, "b")).as("a source is not derived from its sibling").isPresent();
    assertThat(store.records(SCOPE)).noneMatch(r -> r.content().contains("4471"));
    assertThat(lines)
        .filteredOn(line -> line.outcome() == AdmissionJournal.Outcome.EXCISED)
        .extracting(AdmissionJournal.Entry::recordId)
        .containsExactlyInAnyOrder("a", "s", "t", "arc");
    assertThat(lines)
        .filteredOn(line -> line.recordId().equals("s"))
        .singleElement()
        .satisfies(line -> assertThat(line.detail()).contains("derived from").contains("a"));
  }

  @Test
  void segmentErasureTakesTheDerivedRecordsAndCountsThem() {
    var certificate = store.erase(SCOPE, "req-1", T1, "dpo", true);

    assertThat(certificate.recordsErased()).isEqualTo(6);
    assertThat(store.records(SCOPE)).isEmpty();
    assertThat(store.derivedAffectedBy(SCOPE, List.of("a"))).isEmpty();
  }
}
