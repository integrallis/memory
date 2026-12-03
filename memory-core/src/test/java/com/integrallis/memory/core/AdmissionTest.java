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
import com.integrallis.memory.api.inference.PredicateResolver;
import com.integrallis.memory.api.inference.PredicateVocabulary;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.temporal.InvalidationReason;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Admission: what happens when a candidate memory meets what the store already holds.
 *
 * <p>The stage order is load-bearing and pinned here: exact-hash dedup, then structural
 * contradiction, then semantic dedup. Running semantic dedup before contradiction detection
 * swallows contradictions as near-duplicates — a corrected finding from MemClaw (arXiv 2606.24535),
 * where the wrong order rejected over half the contradictions the benchmark asked about. A
 * contradiction is exactly the kind of memory that <em>looks</em> like a near-duplicate.
 *
 * <p>The other invariant pinned here: admission never discards raw memory. A contradicted memory is
 * invalidated by claim — it remains readable as of the time it was believed (arXiv 2608.28978:
 * never discard raw).
 */
class AdmissionTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant T1 = Instant.parse("2026-04-01T00:00:00Z");

  private MemoryStore store;
  private final List<AdmissionDecision> observed = new ArrayList<>();

  @BeforeEach
  void setUp() {
    store =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(3),
            null,
            com.integrallis.memory.api.query.RetrievalSettings.defaults().semanticOnly());
  }

  @AfterEach
  void tearDown() {
    store.close();
  }

  private MemoryRecord record(String id, String content, Map<String, String> metadata, Instant at) {
    return MemoryRecord.create(id, SCOPE, MemoryType.SEMANTIC, content, metadata, at);
  }

  private AdmissionDecision admit(MemoryRecord candidate, float... embedding) {
    return store.admit(
        candidate,
        embedding,
        AdmissionSettings.defaults(),
        observed::add,
        T1,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));
  }

  // --- admitted -------------------------------------------------------------

  @Test
  void aNovelMemoryIsAdmittedAndStored() {
    var decision = admit(record("m1", "Jordan prefers email.", Map.of(), T0), 1, 0, 0);

    assertThat(decision).isInstanceOf(AdmissionDecision.Admitted.class);
    assertThat(store.get(SCOPE, "m1")).isPresent();
  }

  // --- exact duplicates -----------------------------------------------------

  @Test
  void anExactDuplicateIsNotStoredTwiceAndNamesTheOriginal() {
    admit(record("m1", "Jordan prefers email.", Map.of(), T0), 1, 0, 0);
    var decision = admit(record("m2", "Jordan prefers email.", Map.of(), T0), 1, 0, 0);

    assertThat(decision)
        .isInstanceOfSatisfying(
            AdmissionDecision.ExactDuplicate.class,
            duplicate -> assertThat(duplicate.existingId()).isEqualTo("m1"));
    assertThat(store.get(SCOPE, "m2")).isEmpty();
  }

  @Test
  void exactDuplicationIsJudgedWithinTheSegmentNotAcrossTenants() {
    admit(record("m1", "Jordan prefers email.", Map.of(), T0), 1, 0, 0);

    var otherTenant =
        MemoryRecord.create(
            "m1",
            MemoryScope.of("globex", "jordan"),
            MemoryType.SEMANTIC,
            "Jordan prefers email.",
            Map.of(),
            T0);
    var decision =
        store.admit(
            otherTenant,
            new float[] {1, 0, 0},
            AdmissionSettings.defaults(),
            observed::add,
            T1,
            com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                "test: writes the engine directly"));

    assertThat(decision).isInstanceOf(AdmissionDecision.Admitted.class);
  }

  // --- structural contradiction ---------------------------------------------

  @Test
  void aContradictionAdmitsTheNewAndInvalidatesTheOldByClaim() {
    var claimKey = Map.of("subject", "jordan", "predicate", "contact-preference");
    admit(record("old", "Jordan prefers email.", claimKey, T0), 1, 0, 0);

    var decision = admit(record("new", "Jordan prefers phone.", claimKey, T1), 0.9f, 0.1f, 0);

    assertThat(decision)
        .isInstanceOfSatisfying(
            AdmissionDecision.Contradicts.class,
            contradicts -> assertThat(contradicts.invalidatedId()).isEqualTo("old"));

    // Both survive: the new one valid, the old invalidated-as-of-T1 but never deleted.
    var admitted = store.get(SCOPE, "new").orElseThrow();
    assertThat(admitted.validity().isValidAt(T1)).isTrue();

    var invalidated = store.get(SCOPE, "old").orElseThrow();
    assertThat(invalidated.validity().isValidAt(T1)).isFalse();
    assertThat(invalidated.validity().isValidAt(T0)).isTrue(); // history intact
    assertThat(invalidated.validity().invalidations())
        .anySatisfy(
            claim -> {
              assertThat(claim.reason()).isEqualTo(InvalidationReason.CONTRADICTED);
              assertThat(claim.causeContentHash()).contains(admitted.contentHash());
            });
  }

  @Test
  void sameSubjectAndPredicateWithIdenticalContentIsNotAContradiction() {
    var claimKey = Map.of("subject", "jordan", "predicate", "contact-preference");
    admit(record("old", "Jordan prefers email.", claimKey, T0), 1, 0, 0);
    var decision = admit(record("new", "Jordan prefers email.", claimKey, T0), 1, 0, 0);

    assertThat(decision).isInstanceOf(AdmissionDecision.ExactDuplicate.class);
  }

  @Test
  void differentPredicatesDoNotContradict() {
    admit(
        record(
            "a",
            "Jordan prefers email.",
            Map.of("subject", "jordan", "predicate", "contact-preference"),
            T0),
        1,
        0,
        0);
    var decision =
        admit(
            record(
                "b",
                "Jordan works at CloudScale.",
                Map.of("subject", "jordan", "predicate", "employer"),
                T1),
            0,
            1,
            0);

    assertThat(decision).isInstanceOf(AdmissionDecision.Admitted.class);
  }

  // --- the load-bearing ordering --------------------------------------------

  @Test
  void supersessionLeavesAPointerAtBothEnds() {
    var claimKey = Map.of("subject", "jordan", "predicate", "contact-preference");
    admit(record("old", "Jordan prefers email.", claimKey, T0), 1, 0, 0);
    admit(record("new", "Jordan prefers phone.", claimKey, T1), 0.9f, 0.1f, 0);

    // The navigation step conflict resolution actually needs. The invalidation already recorded
    // *that* the old claim was superseded, and by what content — but not by which record, so a
    // reader who retrieved the stale claim could not reach the current one without re-deriving it
    // from the whole segment.
    assertThat(store.get(SCOPE, "old").orElseThrow().metadata())
        .containsEntry(MemoryStore.SUPERSEDED_BY_KEY, "new");
    assertThat(store.get(SCOPE, "new").orElseThrow().metadata())
        .containsEntry(MemoryStore.SUPERSEDES_KEY, "old");
  }

  @Test
  void aSemanticallySimilarContradictionIsReportedAsContradictionNotNearDuplicate() {
    // The MemClaw correction: "prefers email" and "prefers phone" are semantically close, and a
    // pipeline that runs semantic dedup first swallows the contradiction as a near-duplicate.
    var claimKey = Map.of("subject", "jordan", "predicate", "contact-preference");
    admit(record("old", "Jordan prefers email.", claimKey, T0), 1, 0, 0);

    var decision = admit(record("new", "Jordan prefers phone.", claimKey, T1), 0.99f, 0.14f, 0);

    assertThat(decision).isInstanceOf(AdmissionDecision.Contradicts.class);
  }

  @Test
  void multiValuedPredicatesMustNotSupersedeEachOther() {
    // A person can speak two languages. Supersession keyed on (subject, predicate) string
    // equality cannot tell "the employer changed" from "another language was added".
    //
    // The deployment says so by declaring the relation. It used to be able to say so by writing
    // cardinality on each record, and that is exactly what was removed: a per-claim guess let one
    // predicate disagree with itself between records. Declaring it is now the only way, which is
    // the point -- this test would pass either way, so it names the mechanism it relies on.
    store.predicateSchema(
        PredicateResolver.using(
            term ->
                term.equals("language")
                    ? Optional.of(
                        new PredicateVocabulary.Term(
                            "language", Optional.of(false), Optional.empty()))
                    : Optional.empty()));
    var language = Map.of("subject", "jordan", "predicate", "language");
    admit(record("l1", "Jordan speaks French.", language, T0), 1, 0, 0);

    var decision = admit(record("l2", "Jordan speaks German.", language, T1), 0.9f, 0.1f, 0);

    assertThat(decision).isNotInstanceOf(AdmissionDecision.Contradicts.class);
  }

  @Test
  void anUndeclaredRelationSupersedesWhateverTheExtractorWrote() {
    // The removal, from the admission side: the same two claims with no declaration now retire
    // one another, and writing "many" on the record does not stop it.
    var guessed =
        Map.of("subject", "jordan", "predicate", "language", MemoryStore.CARDINALITY_KEY, "many");
    admit(record("l1", "Jordan speaks French.", guessed, T0), 1, 0, 0);

    var decision = admit(record("l2", "Jordan speaks German.", guessed, T1), 0.9f, 0.1f, 0);

    assertThat(decision).isInstanceOf(AdmissionDecision.Contradicts.class);
  }

  // --- semantic near-duplicates ---------------------------------------------

  @Test
  void nearDuplicationIsJudgedWithinTheTypeNotAcrossTypes() {
    // An audit or deliberation record can sit at cosine 1.0 from a semantic memory without being
    // any kind of duplicate of it — the reference system could not even compare across types,
    // since each type module held its own store. Found live when a governance pipeline's board
    // message was reported as a near-duplicate of the memory it deliberated about.
    admit(record("m1", "Jordan prefers email.", Map.of(), T0), 1, 0, 0);

    var auditNote =
        MemoryRecord.create(
            "a1", SCOPE, "forge.deliberation", "VERDICT: retire nothing.", Map.of(), T0);
    var decision = admit(auditNote, 1, 0, 0);

    assertThat(decision).isInstanceOf(AdmissionDecision.Admitted.class);
  }

  @Test
  void aNearDuplicateIsAdmittedButReportedWithItsNeighbour() {
    admit(record("m1", "Jordan likes to be emailed.", Map.of(), T0), 1, 0, 0);

    var decision =
        admit(record("m2", "Jordan prefers contact by email.", Map.of(), T0), 0.99f, 0.14f, 0);

    // Admitted, not merged: consolidation is a curation decision made later with more evidence,
    // and silently dropping the new phrasing would discard raw memory.
    assertThat(decision)
        .isInstanceOfSatisfying(
            AdmissionDecision.NearDuplicate.class,
            near -> {
              assertThat(near.existingId()).isEqualTo("m1");
              assertThat(near.similarity()).isGreaterThan(0.9);
            });
    assertThat(store.get(SCOPE, "m2")).isPresent();
  }

  @Test
  void nearDuplicateDetectionIsAThresholdAndTheThresholdIsAKnob() {
    admit(record("m1", "Jordan likes to be emailed.", Map.of(), T0), 1, 0, 0);

    var strict = AdmissionSettings.defaults().withNearDuplicateSimilarity(0.999);
    var decision =
        store.admit(
            record("m2", "Jordan prefers contact by email.", Map.of(), T0),
            new float[] {0.99f, 0.14f, 0},
            strict,
            observed::add,
            T1,
            com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                "test: writes the engine directly"));

    assertThat(decision).isInstanceOf(AdmissionDecision.Admitted.class);
  }

  // --- ablation switches and the governor -----------------------------------

  @Test
  void eachStageCanBeSwitchedOffIndependently() {
    var claimKey = Map.of("subject", "jordan", "predicate", "contact-preference");
    admit(record("old", "Jordan prefers email.", claimKey, T0), 1, 0, 0);

    var noContradiction = AdmissionSettings.defaults().withoutContradictionDetection();
    var decision =
        store.admit(
            record("new", "Jordan prefers phone.", claimKey, T1),
            new float[] {0, 0, 1},
            noContradiction,
            observed::add,
            T1,
            com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                "test: writes the engine directly"));
    assertThat(decision).isInstanceOf(AdmissionDecision.Admitted.class);

    var noDedup = AdmissionSettings.defaults().withoutExactDedup();
    var again =
        store.admit(
            record("copy", "Jordan prefers email.", claimKey, T0),
            new float[] {0, 1, 0},
            noDedup,
            observed::add,
            T1,
            com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                "test: writes the engine directly"));
    // With exact dedup off, the identical content admits (and here contradicts nothing: content
    // equal), proving the switch changes behaviour rather than silently doing nothing.
    assertThat(again).isNotInstanceOf(AdmissionDecision.ExactDuplicate.class);
  }

  @Test
  void theGovernorSeesEveryDecisionInOrder() {
    admit(record("m1", "Jordan prefers email.", Map.of(), T0), 1, 0, 0);
    admit(record("m2", "Jordan prefers email.", Map.of(), T0), 1, 0, 0);

    assertThat(observed).hasSize(2);
    assertThat(observed.get(0)).isInstanceOf(AdmissionDecision.Admitted.class);
    assertThat(observed.get(1)).isInstanceOf(AdmissionDecision.ExactDuplicate.class);
  }

  @Test
  void theDefaultGovernorIsANoOpSoTheLibraryStandsAloneWithoutOne() {
    var decision =
        store.admit(
            record("m1", "Jordan prefers email.", Map.of(), T0),
            new float[] {1, 0, 0},
            AdmissionSettings.defaults(),
            MemoryGovernor.none(),
            T1,
            com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                "test: writes the engine directly"));
    assertThat(decision).isInstanceOf(AdmissionDecision.Admitted.class);
  }
}
