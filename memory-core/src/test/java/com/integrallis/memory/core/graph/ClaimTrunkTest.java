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
package com.integrallis.memory.core.graph;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.MemoryGovernor;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.api.temporal.InvalidationClaim;
import com.integrallis.memory.api.temporal.InvalidationReason;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** Compacting a claim neighbourhood into one retrieval unit, history included. */
class ClaimTrunkTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "reader");
  private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");
  private static final Instant NOW = Instant.parse("2026-06-01T00:00:00Z");

  private final MemoryStore store =
      new MemoryStore(
          new InMemoryDocumentStore(),
          new BruteForceVectorIndex(16),
          new Bm25TextIndex(),
          RetrievalSettings.defaults());

  private int axis;

  @AfterEach
  void tearDown() {
    store.close();
  }

  private void claim(
      String id, String subject, String predicate, String object, String text, Instant at) {
    claim(
        id,
        subject,
        predicate,
        object,
        text,
        at,
        com.integrallis.memory.api.security.AccessPolicy.defaults());
  }

  private void claim(
      String id,
      String subject,
      String predicate,
      String object,
      String text,
      Instant at,
      com.integrallis.memory.api.security.AccessPolicy access) {
    var metadata = new LinkedHashMap<String, String>();
    metadata.put(ClaimGraph.SUBJECT_KEY, subject);
    metadata.put(ClaimGraph.PREDICATE_KEY, predicate);
    metadata.put(ClaimGraph.OBJECT_KEY, object);
    // A distinct axis per claim: identical vectors would be semantic duplicates and admission would
    // reject them, so the fixture would be measuring dedup and reporting it as compaction.
    var vector = new float[16];
    vector[axis++ % 16] = 1.0f;
    store.admit(
        MemoryRecord.create(id, SCOPE, MemoryType.SEMANTIC, text, metadata, at).withAccess(access),
        vector,
        AdmissionSettings.defaults(),
        MemoryGovernor.none(),
        at,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));
  }

  @Test
  void aChangedValueIsNarratedAsAHistoryRatherThanAsAContradiction() {
    claim("c1", "igor-of-kiev", "spouse", "Olga of Kiev", "Igor married Olga.", T0);
    claim(
        "c2",
        "igor-of-kiev",
        "spouse",
        "Nadia of Kiev",
        "Igor married Nadia.",
        T0.plus(Duration.ofDays(60)));

    var trunk = trunkFor("igor-of-kiev");

    // Both values in one line, in the order believed, with the superseded one bounded. Handing a
    // model two claims that disagree gives it a puzzle; one line saying which held when is an
    // answer.
    assertThat(trunk.narrative())
        .contains("spouse: Olga of Kiev [until", "then Nadia of Kiev [current]");
    assertThat(trunk.claims()).hasSize(2); // the superseded claim is carried, not dropped
  }

  @Test
  void aTrunkCarriesTheHopsAWalkWouldHaveHadToTake() {
    // The multi-hop shape: the question names Igor, the answer is a property of someone else.
    claim("c1", "igor-of-kiev", "spouse", "Olga of Kiev", "Igor married Olga.", T0);
    claim("c2", "olga-of-kiev", "death-place", "Rodez", "Olga died in Rodez.", T0);

    var trunk = trunkFor("igor-of-kiev");

    // One retrieval unit holds both ends of the chain, so nothing has to be walked at query time.
    assertThat(trunk.narrative()).contains("spouse: Olga of Kiev", "death-place: Rodez");
    assertThat(trunk.sourceIds()).containsExactlyInAnyOrder("c1", "c2");
  }

  @Test
  void aChainStaysWholeInsideOneTrunk() {
    // The property that decides whether a trunk is useful at all. Partitioning claims -- one claim,
    // one trunk -- guarantees the opposite: each entity's claims go to its own trunk, so an n-hop
    // chain is split across n trunks and retrieving the anchor's trunk yields hop one alone.
    // Measured by hand on a real sample: the partitioned trunk for "Our Mutual Friend" held only
    // its author, while the overlapping two-hop trunk held the chain through to the answer.
    claim("c1", "our-mutual-friend", "author", "Charles Dickens", "Dickens wrote it.", T0);
    claim("c2", "charles-dickens", "spouse", "Catherine Dickens", "Dickens married Catherine.", T0);
    claim("c3", "catherine-dickens", "citizen", "Belgium", "Catherine is Belgian.", T0);

    var trunk = trunkFor("our-mutual-friend");

    assertThat(trunk.narrative()).contains("Charles Dickens", "Catherine Dickens", "Belgium");
  }

  @Test
  void aClaimMayAppearInSeveralTrunksButOnlyOncePerTrunk() {
    claim("c1", "igor-of-kiev", "spouse", "Olga of Kiev", "Igor married Olga.", T0);
    claim("c2", "olga-of-kiev", "death-place", "Rodez", "Olga died in Rodez.", T0);

    var trunks = ClaimTrunk.compact(store, SCOPE, 2, 50, NOW);

    // Duplication across trunks is the price of keeping chains whole, and is paid deliberately.
    // Duplication *within* one trunk is just waste, and is not.
    for (var trunk : trunks) {
      assertThat(trunk.sourceIds()).doesNotHaveDuplicates();
    }
    assertThat(trunks.stream().anyMatch(t -> t.sourceIds().size() > 1)).isTrue();
  }

  @Test
  void aHubEntityCannotSwallowTheCorpus() {
    for (var i = 0; i < 12; i++) {
      claim("c" + i, "hub", "relates-to", "thing" + i, "Hub relates to thing " + i + ".", T0);
    }

    var trunks = ClaimTrunk.compact(store, SCOPE, 3, 5, NOW);

    // Connected components of a claim graph are usually one blob, so the bound is what makes a
    // trunk a unit rather than the whole store rendered as a string.
    assertThat(trunks).isNotEmpty();
    assertThat(trunks).allSatisfy(trunk -> assertThat(trunk.claims()).hasSizeLessThanOrEqualTo(5));
  }

  @Test
  void memoriesWithoutClaimShapeAreIgnoredNotBroken() {
    store.admit(
        MemoryRecord.create(
            "prose", SCOPE, MemoryType.SEMANTIC, "A paragraph with no claim shape.", Map.of(), T0),
        new float[16],
        AdmissionSettings.defaults(),
        MemoryGovernor.none(),
        T0,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));
    claim("c1", "igor-of-kiev", "spouse", "Olga of Kiev", "Igor married Olga.", T0);

    assertThat(ClaimTrunk.compact(store, SCOPE, 2, 50, NOW))
        .singleElement()
        .satisfies(trunk -> assertThat(trunk.sourceIds()).containsExactly("c1"));
  }

  @Test
  void aTrunkIsFindableByEveryEntityItCoversNotOnlyItsAnchor() {
    claim("c1", "igor-of-kiev", "spouse", "Olga of Kiev", "Igor married Olga.", T0);
    claim("c2", "olga-of-kiev", "death-place", "Rodez", "Olga died in Rodez.", T0);

    var trunk = trunkFor("igor-of-kiev");

    // The inventory, and the header that makes it reachable. A question naming Olga or Rodez must
    // be able to find Igor's trunk; the anchor is how claims were grouped, not how readers ask.
    assertThat(trunk.entities()).contains("igor-of-kiev", "olga-of-kiev", "rodez");
    assertThat(trunk.predicates()).containsExactlyInAnyOrder("spouse", "death-place");
    assertThat(trunk.narrative().lines().findFirst().orElseThrow())
        .contains("spouse", "death-place", "Olga of Kiev", "Rodez");
  }

  @Test
  void aContestedTrunkSaysSoAndCountsHowContested() {
    claim("c1", "igor-of-kiev", "spouse", "Olga of Kiev", "Igor married Olga.", T0);
    claim(
        "c2",
        "igor-of-kiev",
        "spouse",
        "Nadia of Kiev",
        "Igor married Nadia.",
        T0.plus(Duration.ofDays(60)));
    claim("c3", "thomas-kyd", "birth-place", "London", "Thomas Kyd was born in London.", T0);

    // A conflict-resolution question is by construction one where a value changed, so being able
    // to prefer contested neighbourhoods is a signal only a store that keeps its history can give.
    assertThat(trunkFor("igor-of-kiev").hasHistory()).isTrue();
    assertThat(trunkFor("igor-of-kiev").churn()).isEqualTo(1);
    assertThat(trunkFor("thomas-kyd").hasHistory()).isFalse();
  }

  /**
   * #267, E128: a claim closed by a deletion, a forget or an erasure is not history, so no trunk
   * compacts it, while the claims beside it stay covered. Observed on the trunks' sources and text.
   */
  @ParameterizedTest
  @EnumSource(
      value = InvalidationReason.class,
      names = {"RETRACTED", "FORGOTTEN", "ERASED"})
  void aRemovedClaimEntersNoTrunkAndTheClaimsBesideItStayCovered(InvalidationReason reason) {
    claim("c1", "igor-of-kiev", "spouse", "Olga of Kiev", "Igor married Olga.", T0);
    claim("c2", "olga-of-kiev", "death-place", "Rodez", "Olga died in Rodez.", T0);
    remove("c2", reason);

    var trunks = ClaimTrunk.compact(store, SCOPE, 2, 50, NOW);

    assertThat(trunks).flatExtracting(ClaimTrunk.Trunk::sourceIds).doesNotContain("c2");
    assertThat(trunks).flatExtracting(ClaimTrunk.Trunk::sourceIds).contains("c1");
    for (var trunk : trunks) {
      assertThat(states(trunk, "olga-of-kiev", "death-place", "Rodez"))
          .as("trunk %s narrates the removed claim", trunk.anchor())
          .isFalse();
    }
  }

  /**
   * #267, owner decision 2026-11-09: a claim whose replacement was later removed stays closed, but
   * its narration carries no end time, so nothing shows that a replacement existed.
   */
  @ParameterizedTest
  @EnumSource(
      value = InvalidationReason.class,
      names = {"RETRACTED", "FORGOTTEN"})
  void aClaimWhoseReplacementWasRemovedIsNarratedWithoutAnEndTime(InvalidationReason reason) {
    claim("c1", "igor-of-kiev", "spouse", "Olga of Kiev", "Igor married Olga.", T0);
    claim(
        "c2",
        "igor-of-kiev",
        "spouse",
        "Nadia of Kiev",
        "Igor married Nadia.",
        T0.plus(Duration.ofDays(60)));
    remove("c2", reason);

    var trunk = trunkFor("igor-of-kiev");

    assertThat(trunk.sourceIds()).containsExactly("c1");
    assertThat(trunk.narrative())
        .contains("spouse: Olga of Kiev [not current]")
        .doesNotContain("[until", "[current]", "Nadia");
    // Nothing counts it as superseded either: churn is the other place a replacement would show.
    assertThat(trunk.churn()).isZero();
    assertThat(trunk.hasHistory()).isFalse();
    // Closed still: the removal of its replacement does not make it current again.
    assertThat(store.get(SCOPE, "c1").orElseThrow().validity().isValidAt(NOW)).isFalse();
  }

  /** The other half of the rule: while the replacement stands, the end time is shown. */
  @Test
  void aClaimWhoseReplacementStandsKeepsItsEndTime() {
    claim("c1", "igor-of-kiev", "spouse", "Olga of Kiev", "Igor married Olga.", T0);
    claim(
        "c2",
        "igor-of-kiev",
        "spouse",
        "Nadia of Kiev",
        "Igor married Nadia.",
        T0.plus(Duration.ofDays(60)));
    claim("c3", "igor-of-kiev", "birth-place", "Novgorod", "Igor was born in Novgorod.", T0);
    remove("c3", InvalidationReason.RETRACTED);

    var trunk = trunkFor("igor-of-kiev");

    assertThat(trunk.narrative())
        .contains("spouse: Olga of Kiev [until 2026-03-02T00:00:00Z], then Nadia of Kiev [current]")
        .doesNotContain("Novgorod");
    assertThat(trunk.churn()).isEqualTo(1);
  }

  /**
   * A removed value in the middle of a history: its predecessor loses the end time it closed, and
   * the value after it is narrated as if it followed the predecessor directly.
   */
  @Test
  void aRemovedMiddleValueLeavesItsPredecessorWithoutAnEndTime() {
    claim("c1", "igor-of-kiev", "spouse", "Olga of Kiev", "Igor married Olga.", T0);
    claim(
        "c2",
        "igor-of-kiev",
        "spouse",
        "Nadia of Kiev",
        "Igor married Nadia.",
        T0.plus(Duration.ofDays(60)));
    claim(
        "c3",
        "igor-of-kiev",
        "spouse",
        "Maria of Kiev",
        "Igor married Maria.",
        T0.plus(Duration.ofDays(120)));
    remove("c2", InvalidationReason.RETRACTED);

    var trunk = trunkFor("igor-of-kiev");

    assertThat(trunk.narrative())
        .contains("spouse: Olga of Kiev [not current], then Maria of Kiev [current]")
        .doesNotContain("Nadia", "[until");
  }

  /**
   * A trunk whose claim limit took the earlier value but not its replacement does not cite the
   * replacement, yet dates the earlier value by it. Removing the replacement must re-write that
   * trunk too, without the date.
   */
  @Test
  void aTrunkThatDatedAClaimByTheRemovedReplacementIsWrittenAgainWithoutTheDate() {
    claim("c1", "igor-of-kiev", "spouse", "Olga of Kiev", "Igor married Olga.", T0);
    claim(
        "c2",
        "igor-of-kiev",
        "spouse",
        "Nadia of Kiev",
        "Igor married Nadia.",
        T0.plus(Duration.ofDays(60)));
    var dated =
        "igor of kiev — spouse; mentions Olga of Kiev\n"
            + "  spouse: Olga of Kiev [until 2026-03-02T00:00:00Z]";
    var metadata = new LinkedHashMap<String, String>();
    metadata.put(com.integrallis.memory.api.model.Derivation.DERIVED_FROM_KEY, "c1");
    metadata.put(ClaimTrunk.ANCHOR_KEY, "igor-of-kiev");
    store.admit(
        MemoryRecord.create("t1", SCOPE, ClaimTrunk.TRUNK_TYPE, dated, metadata, T0),
        new float[16],
        AdmissionSettings.defaults().withoutSemanticDedup(),
        MemoryGovernor.none(),
        T0,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));
    remove("c2", InvalidationReason.RETRACTED);
    var at = NOW.minus(Duration.ofDays(1));

    var done =
        ClaimTrunk.rederiveCiting(
            store,
            SCOPE,
            java.util.List.of("c2"),
            () -> at,
            "test",
            record -> true,
            record ->
                store.admit(
                    record,
                    new float[16],
                    AdmissionSettings.defaults().withoutSemanticDedup(),
                    MemoryGovernor.none(),
                    at,
                    com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                        "test: writes the engine directly")),
            plan -> true);

    assertThat(done.retired()).containsExactly("t1");
    assertThat(done.retiredForEndTime()).isEqualTo(1);
    var current =
        store.records(SCOPE).stream()
            .filter(r -> ClaimTrunk.TRUNK_TYPE.equals(r.typeId()))
            .filter(r -> r.validity().isValidAt(NOW))
            .toList();
    assertThat(current)
        .singleElement()
        .satisfies(
            trunk -> {
              assertThat(com.integrallis.memory.api.model.Derivation.sourceIdsOf(trunk))
                  .containsExactly("c1");
              assertThat(trunk.content())
                  .contains("spouse: Olga of Kiev [not current]")
                  .doesNotContain("[until", "Nadia");
            });
  }

  /**
   * Review of #630 (F2): what a re-derived trunk keeps is partitioned by access, as a rebuild
   * partitions it, so kim's PRIVATE claim and a segment claim are narrated in two trunks, each
   * carrying its own claims' access, rather than in one no one could read.
   */
  @Test
  void aReDerivedTrunkIsWrittenOncePerAccessGroupOfWhatItKeeps() {
    claim("c1", "igor-of-kiev", "spouse", "Olga of Kiev", "Igor married Olga.", T0);
    claim(
        "c2",
        "igor-of-kiev",
        "born-in",
        "Kiev",
        "Igor was born in Kiev.",
        T0,
        com.integrallis.memory.api.security.AccessPolicy.ownedBy("kim"));
    assertThat(store.get(SCOPE, "c2").orElseThrow().access().ownerId()).contains("kim");
    claim("c3", "igor-of-kiev", "title", "Prince", "Igor was a prince.", T0);
    var metadata = new LinkedHashMap<String, String>();
    metadata.put(com.integrallis.memory.api.model.Derivation.DERIVED_FROM_KEY, "c1,c2,c3");
    metadata.put(ClaimTrunk.ANCHOR_KEY, "igor-of-kiev");
    store.admit(
        MemoryRecord.create("t1", SCOPE, ClaimTrunk.TRUNK_TYPE, "igor of kiev", metadata, T0),
        new float[16],
        AdmissionSettings.defaults().withoutSemanticDedup(),
        MemoryGovernor.none(),
        T0,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));
    remove("c3", InvalidationReason.RETRACTED);
    var at = NOW.minus(Duration.ofDays(1));

    var done =
        ClaimTrunk.rederiveCiting(
            store,
            SCOPE,
            java.util.List.of("c3"),
            () -> at,
            "test",
            record -> true,
            record ->
                store.admit(
                    record,
                    new float[16],
                    AdmissionSettings.defaults().withoutSemanticDedup(),
                    MemoryGovernor.none(),
                    at,
                    com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                        "test: writes the engine directly")),
            plan -> true);

    assertThat(done.retired()).containsExactly("t1");
    assertThat(done.written()).hasSize(2);
    assertThat(done.notAdmitted()).isZero();
    var current =
        store.records(SCOPE).stream()
            .filter(r -> ClaimTrunk.TRUNK_TYPE.equals(r.typeId()))
            .filter(r -> r.validity().isValidAt(NOW))
            .toList();
    assertThat(current)
        .extracting(r -> com.integrallis.memory.api.model.Derivation.sourceIdsOf(r))
        .containsExactlyInAnyOrder(java.util.List.of("c1"), java.util.List.of("c2"));
    assertThat(current)
        .extracting(MemoryRecord::access)
        .containsExactlyInAnyOrder(
            com.integrallis.memory.api.security.AccessPolicy.defaults(),
            com.integrallis.memory.api.security.AccessPolicy.ownedBy("kim"));
  }

  /**
   * Review 3 of #630 (F3): what a re-derivation leaves out because the caller may not write it is
   * named in the result, so the facade can say so rather than drop it silently.
   */
  @Test
  void aGroupTheCallerMayNotWriteIsNamedAsLeftOut() {
    claim("c1", "igor-of-kiev", "spouse", "Olga of Kiev", "Igor married Olga.", T0);
    claim(
        "c2",
        "igor-of-kiev",
        "born-in",
        "Kiev",
        "Igor was born in Kiev.",
        T0,
        com.integrallis.memory.api.security.AccessPolicy.ownedBy("kim"));
    claim("c3", "igor-of-kiev", "title", "Prince", "Igor was a prince.", T0);
    var metadata = new LinkedHashMap<String, String>();
    metadata.put(com.integrallis.memory.api.model.Derivation.DERIVED_FROM_KEY, "c1,c2,c3");
    metadata.put(ClaimTrunk.ANCHOR_KEY, "igor-of-kiev");
    store.admit(
        MemoryRecord.create("t1", SCOPE, ClaimTrunk.TRUNK_TYPE, "igor of kiev", metadata, T0),
        new float[16],
        AdmissionSettings.defaults().withoutSemanticDedup(),
        MemoryGovernor.none(),
        T0,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));
    remove("c3", InvalidationReason.RETRACTED);
    var at = NOW.minus(Duration.ofDays(1));

    var done =
        ClaimTrunk.rederiveCiting(
            store,
            SCOPE,
            java.util.List.of("c3"),
            () -> at,
            "test",
            record -> record.access().ownerId().isEmpty(),
            record ->
                store.admit(
                    record,
                    new float[16],
                    AdmissionSettings.defaults().withoutSemanticDedup(),
                    MemoryGovernor.none(),
                    at,
                    com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                        "test: writes the engine directly")),
            plan -> true);

    assertThat(done.written()).hasSize(1);
    assertThat(done.leftOut())
        .singleElement()
        .satisfies(line -> assertThat(line).contains("t1", "c2", "kim"));
  }

  /**
   * Review of #645: on the supersede path a trunk is retired only when every access group of its
   * replacement stands in a current trunk. Here the open group's replacement is admitted and kim's
   * is refused (not thrown): the trunk stays current, the open replacement written for it is
   * retired again, and the result names the trunk, so kim's claim is never left in no trunk.
   */
  @Test
  void aSupersededClaimsTrunkStaysCurrentWhenOneGroupsReplacementIsRefused() {
    claim("c1", "igor-of-kiev", "spouse", "Olga of Kiev", "Igor married Olga.", T0);
    claim(
        "c2",
        "igor-of-kiev",
        "born-in",
        "Kiev",
        "Igor was born in Kiev.",
        T0,
        com.integrallis.memory.api.security.AccessPolicy.ownedBy("kim"));
    var metadata = new LinkedHashMap<String, String>();
    metadata.put(com.integrallis.memory.api.model.Derivation.DERIVED_FROM_KEY, "c1,c2");
    metadata.put(ClaimTrunk.ANCHOR_KEY, "igor-of-kiev");
    store.admit(
        MemoryRecord.create("t1", SCOPE, ClaimTrunk.TRUNK_TYPE, "igor of kiev", metadata, T0),
        new float[16],
        AdmissionSettings.defaults().withoutSemanticDedup(),
        MemoryGovernor.none(),
        T0,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));
    var replacementMetadata = new LinkedHashMap<String, String>();
    replacementMetadata.put(ClaimGraph.SUBJECT_KEY, "igor-of-kiev");
    replacementMetadata.put(ClaimGraph.PREDICATE_KEY, "spouse");
    replacementMetadata.put(ClaimGraph.OBJECT_KEY, "Nadia of Kiev");
    var at = NOW.minus(Duration.ofDays(1));
    var vector = new float[16];
    vector[15] = 1.0f;
    store.supersede(
        SCOPE,
        "c1",
        null,
        MemoryRecord.create(
            "c1b", SCOPE, "semantic", "Igor married Nadia.", replacementMetadata, at),
        vector,
        AdmissionSettings.defaults().withoutSemanticDedup(),
        MemoryGovernor.none(),
        at,
        "test",
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));
    assertThat(store.get(SCOPE, "c1").orElseThrow().validity().isOpenValidity()).isFalse();

    var done =
        ClaimTrunk.rederiveSuperseded(
            store,
            SCOPE,
            java.util.List.of("c1"),
            () -> at,
            "test",
            record -> true,
            record ->
                record.access().ownerId().isPresent()
                    ? new com.integrallis.memory.api.admission.AdmissionDecision.Refused(
                        record, "test: refused")
                    : store.admit(
                        record,
                        new float[16],
                        AdmissionSettings.defaults().withoutSemanticDedup(),
                        MemoryGovernor.none(),
                        at,
                        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                            "test: writes the engine directly")),
            plan -> true);

    assertThat(done.retired()).isEmpty();
    assertThat(done.written()).isEmpty();
    assertThat(done.leftOut()).anySatisfy(line -> assertThat(line).contains("t1"));
    var current =
        store.records(SCOPE).stream()
            .filter(r -> ClaimTrunk.TRUNK_TYPE.equals(r.typeId()))
            .filter(r -> r.validity().isOpenValidity() && r.validity().isCurrentRecord())
            .toList();
    assertThat(current).extracting(MemoryRecord::id).containsExactly("t1");
  }

  private void remove(String id, InvalidationReason reason) {
    var at = NOW.minus(Duration.ofDays(1));
    assertThat(store.invalidate(SCOPE, id, InvalidationClaim.of(at, reason, "test", at))).isTrue();
  }

  /**
   * Whether a trunk's narration states (subject, predicate, object) on one property line: E128's
   * strict check. A property line is two spaces, the subject only when it is not the anchor, the
   * predicate, {@code ": "}, then values joined by {@code ", then "}, each with its tag.
   */
  static boolean states(ClaimTrunk.Trunk trunk, String subject, String predicate, String object) {
    return states(trunk.narrative(), trunk.anchor(), subject, predicate, object);
  }

  static boolean states(
      String narrative, String anchor, String subject, String predicate, String object) {
    var lines = narrative.split("\n");
    for (var i = 1; i < lines.length; i++) {
      var line = lines[i];
      if (!line.startsWith("  ") || !line.contains(": ")) {
        continue;
      }
      var body = line.substring(2);
      var head = body.substring(0, body.indexOf(": "));
      var space = head.lastIndexOf(' ');
      var lineSubject =
          space < 0 ? anchor : head.substring(0, space).toLowerCase(Locale.ROOT).replace(' ', '-');
      var linePredicate = space < 0 ? head : head.substring(space + 1);
      if (!lineSubject.equals(subject) || !linePredicate.equals(predicate)) {
        continue;
      }
      for (var value : body.substring(body.indexOf(": ") + 2).split(", then ", -1)) {
        if (value.replaceFirst(" \\[[^\\]]*\\]$", "").equals(object)) {
          return true;
        }
      }
    }
    return false;
  }

  private ClaimTrunk.Trunk trunkFor(String anchor) {
    return ClaimTrunk.compact(store, SCOPE, 2, 50, NOW).stream()
        .filter(trunk -> trunk.anchor().equals(anchor))
        .findFirst()
        .orElseThrow(() -> new AssertionError("no trunk anchored on " + anchor));
  }
}
