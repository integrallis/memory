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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.admission.AdmissionJournal;
import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.StaleWriteException;
import com.integrallis.memory.api.admission.WritePolicies;
import com.integrallis.memory.api.admission.WritePolicy;
import com.integrallis.memory.api.inference.PredicateEquivalence;
import com.integrallis.memory.api.inference.PredicateResolver;
import com.integrallis.memory.api.inference.PredicateVocabulary;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.core.consolidation.PredicateConsolidationPlan;
import com.integrallis.memory.core.consolidation.PredicateConsolidationPlan.Supersession;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * #54: predicate consolidation over history as a dry run. Proposing changes nothing, byte for byte;
 * applying is a separate compare-and-set call that is journalled; reverting restores the current
 * view.
 *
 * <p>The fixture is the measured failure the whole feature exists for: one relation extracted as
 * {@code location} on one document and {@code located-in} on the next, so the later correction
 * never meets the earlier claim (proposal table, 2026-09-07: superseded 3 of 6). The signal is a
 * declared vocabulary, the only {@link PredicateEquivalence} that exists today; {@code founded-by}
 * and {@code founded-in} ride along as the pair that must never fuse.
 */
class PredicateConsolidationTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "atlas");
  private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");
  private static final Instant T1 = Instant.parse("2026-02-01T00:00:00Z");
  private static final Instant T2 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant NOW = Instant.parse("2026-06-01T00:00:00Z");
  private static final Instant LATER = Instant.parse("2026-07-01T00:00:00Z");

  private static final PredicateVocabulary VOCABULARY =
      PredicateVocabulary.of(
          Map.of(
              "location", PredicateVocabulary.Term.of("location"),
              "located-in", PredicateVocabulary.Term.of("location"),
              "founded-by", PredicateVocabulary.Term.of("founder"),
              "founded-in", PredicateVocabulary.Term.of("founding-place")));

  private static final PredicateEquivalence SIGNAL =
      PredicateEquivalence.fromVocabulary(VOCABULARY);

  @TempDir Path dir;

  private InMemoryDocumentStore documents;
  private MemoryStore store;
  private AdmissionJournal.FileJournal journal;
  private Path journalFile;
  private int vector;

  @BeforeEach
  void setUp() {
    documents = new InMemoryDocumentStore();
    store =
        new MemoryStore(
            documents,
            new BruteForceVectorIndex(8),
            null,
            RetrievalSettings.defaults().semanticOnly());
    journalFile = dir.resolve("journal.ndjson");
    journal = AdmissionJournal.toFile(journalFile);
    store.admissionJournal(journal);
  }

  @AfterEach
  void tearDown() {
    journal.close();
    store.close();
  }

  private void claim(String id, String subject, String predicate, String content, Instant at) {
    claim(id, Map.of("subject", subject, "predicate", predicate), content, at);
  }

  private void claim(
      String id, String subject, String predicate, String object, String content, Instant at) {
    claim(id, Map.of("subject", subject, "predicate", predicate, "object", object), content, at);
  }

  private void claim(String id, Map<String, String> metadata, String content, Instant at) {
    var embedding = new float[8];
    embedding[vector++ % 8] = 1f;
    store.admit(
        MemoryRecord.create(id, SCOPE, MemoryType.SEMANTIC, content, metadata, at),
        embedding,
        AdmissionSettings.defaults(),
        d -> {},
        at,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));
  }

  /** The measured failure: a correction under another spelling, and a pair that must not fuse. */
  private void bengaluru() {
    claim("asia", "bengaluru", "location", "Bengaluru is in Asia.", T0);
    claim("delhi", "delhi", "location", "Delhi is in Asia.", T0);
    claim("oceania", "bengaluru", "located-in", "Bengaluru is in Oceania.", T1);
    claim("founder", "acme", "founded-by", "Acme was founded by Ada.", T0);
    claim("place", "acme", "founded-in", "Acme was founded in Leeds.", T0);
  }

  private PredicateConsolidationPlan propose() {
    return store.proposePredicateConsolidation(SCOPE, SIGNAL, "vocabulary:test");
  }

  /** What the scope believes at an instant: (subject, predicate, content) of every valid claim. */
  private Set<List<String>> believed(Instant at) {
    var out = new HashSet<List<String>>();
    for (var r : store.records(SCOPE)) {
      if (r.validity().isValidAt(at) && r.metadata().containsKey("subject")) {
        out.add(List.of(r.metadata().get("subject"), r.metadata().get("predicate"), r.content()));
      }
    }
    return out;
  }

  /** Every stored document, byte for byte, plus the journal file. */
  private Map<String, String> snapshot() throws IOException {
    var all = new TreeMap<String, String>();
    for (var key : documents.keysWithPrefix("")) {
      all.put(key, documents.get(key).orElseThrow());
    }
    all.put("<journal>", Files.readString(journalFile));
    return all;
  }

  private List<AdmissionJournal.Entry> journalLines() {
    return journal.read().orElseThrow();
  }

  @Test
  void theDefaultSignalProposesNothing() {
    bengaluru();

    var plan = store.proposePredicateConsolidation(SCOPE);

    assertThat(plan.isEmpty()).isTrue();
    assertThat(plan.moves()).isEmpty();
    assertThat(plan.newlyFiring()).isEmpty();
    assertThat(plan.signal()).isEqualTo("installed equivalence (none)");
    assertThat(plan.totals().keysAfter()).isEqualTo(plan.totals().keysBefore());
  }

  @Test
  void aDeclaredVocabularyProposesTheMergeWithItsEvidenceCounts() {
    bengaluru();

    var plan = propose();

    assertThat(plan.merges()).hasSize(1);
    var merge = plan.merges().getFirst();
    assertThat(merge.target()).isEqualTo("location");
    assertThat(merge.members())
        .containsExactly(
            new PredicateConsolidationPlan.Member("location", 2, 2),
            new PredicateConsolidationPlan.Member("located-in", 1, 1));
    assertThat(merge.signalEdges()).contains("located-in -> location", "location -> located-in");
    assertThat(merge.sharedSubjects()).isEqualTo(1);
    assertThat(merge.keysBefore()).isEqualTo(3);
    assertThat(merge.keysAfter()).isEqualTo(2);
    assertThat(plan.moves())
        .containsExactly(
            new PredicateConsolidationPlan.KeyMove(
                "oceania", "bengaluru", "located-in", "location"));
    assertThat(plan.newlyFiring())
        .containsExactly(
            new Supersession("bengaluru", "asia", "location", "oceania", "located-in"));
    assertThat(plan.stoppedFiring()).isEmpty();
    assertThat(plan.totals()).isEqualTo(new PredicateConsolidationPlan.Totals(5, 4, 3, 5, 4, 0));
    assertThat(plan.render())
        .contains(
            "merge -> location", "located-in (claims=1, subjects=1)", "newly fires: bengaluru");
  }

  @Test
  void relationsTheSignalKeepsApartAreNeverMergedHoweverAlikeTheyRead() {
    // founded-by / founded-in embed at 0.889, the measurement that rejected name similarity.
    bengaluru();

    var plan = propose();

    assertThat(plan.merges())
        .flatExtracting(PredicateConsolidationPlan.Merge::members)
        .extracting(PredicateConsolidationPlan.Member::predicate)
        .doesNotContain("founded-by", "founded-in");
    assertThat(plan.moves()).noneMatch(m -> m.subject().equals("acme"));
  }

  @Test
  void aClaimFromAnotherSpellingBetweenTwoStopsTheirSupersessionAndFiresTwoNewOnes() {
    claim("a", "bengaluru", "location", "Bengaluru is in Asia.", T0);
    claim("c", "bengaluru", "located-in", "Bengaluru is in Europe.", T1);
    claim("b", "bengaluru", "location", "Bengaluru is in Oceania.", T2);

    var plan = propose();

    assertThat(plan.newlyFiring())
        .containsExactly(
            new Supersession("bengaluru", "a", "location", "c", "located-in"),
            new Supersession("bengaluru", "c", "located-in", "b", "location"));
    assertThat(plan.stoppedFiring())
        .containsExactly(new Supersession("bengaluru", "a", "location", "b", "location"));
  }

  @Test
  void aDeclaredManyValuedRelationIsMergedButNeverSupersedes() {
    var many = new PredicateVocabulary.Term("location", Optional.of(false), Optional.empty());
    store.predicateSchema(
        PredicateResolver.using(
            PredicateVocabulary.of(Map.of("location", many, "located-in", many))));
    bengaluru();

    var plan = propose();

    assertThat(plan.merges()).hasSize(1);
    assertThat(plan.newlyFiring()).isEmpty();
    assertThat(plan.stoppedFiring()).isEmpty();
  }

  @Test
  void theDryRunLeavesTheStoreAndJournalByteIdenticalAndIsDeterministic() throws IOException {
    bengaluru();
    var before = snapshot();
    // Five claim records and a non-empty journal: the comparison below is not over nothing.
    assertThat(before.keySet().stream().filter(k -> k.startsWith("memory:"))).hasSize(5);
    assertThat(before.get("<journal>")).isNotBlank();
    var knownBefore = store.knownPredicates(SCOPE, 100, owner -> true, record -> true).predicates();

    var first = propose();
    var second = propose();
    store.proposePredicateConsolidation(SCOPE);

    assertThat(snapshot()).isEqualTo(before);
    assertThat(store.knownPredicates(SCOPE, 100, owner -> true, record -> true).predicates())
        .isEqualTo(knownBefore);
    assertThat(first).isEqualTo(second);
    assertThat(first.isEmpty()).isFalse();
  }

  @Test
  void applyingIsACompareAndSetAndAStalePlanWritesNoRecord() throws IOException {
    bengaluru();
    var plan = propose();
    claim("late", "bengaluru", "population", "Bengaluru has 13 million people.", T2);
    var before = snapshot();

    assertThatThrownBy(
            () -> store.applyPredicateConsolidation(plan, "operator", WriteAuthority.HUMAN, NOW))
        .isInstanceOf(StaleWriteException.class);

    var after = snapshot();
    var journalAfter = after.remove("<journal>");
    var journalBefore = before.remove("<journal>");
    assertThat(after).isEqualTo(before);
    assertThat(journalAfter).startsWith(journalBefore);
    assertThat(journalLines().getLast().outcome()).isEqualTo(AdmissionJournal.Outcome.CONFLICT);
  }

  @Test
  void applyingRekeysFiresTheCorrectionAndJournalsEveryWrite() {
    bengaluru();
    assertThat(believed(LATER))
        .contains(
            List.of("bengaluru", "location", "Bengaluru is in Asia."),
            List.of("bengaluru", "located-in", "Bengaluru is in Oceania."));
    var plan = propose();
    var journalled = journalLines().size();

    var outcome =
        store.applyPredicateConsolidation(plan, "operator", WriteAuthority.CONSOLIDATION, NOW);

    assertThat(outcome.supersessionsFired()).isEqualTo(1);
    assertThat(outcome.versions()).containsOnlyKeys("asia", "oceania");
    var bengaluru = believed(LATER).stream().filter(c -> c.getFirst().equals("bengaluru")).toList();
    assertThat(bengaluru)
        .containsExactly(List.of("bengaluru", "location", "Bengaluru is in Oceania."));
    // Asia is now history under the merged key, bounded where Oceania begins.
    assertThat(believed(T0)).contains(List.of("bengaluru", "location", "Bengaluru is in Asia."));
    assertThat(store.history(SCOPE, "bengaluru", "location"))
        .extracting(MemoryRecord::id)
        .contains("asia~" + plan.id(), "oceania~" + plan.id());
    var recalled = new HashSet<String>();
    for (var i = 0; i < 8; i++) {
      var query = new float[8];
      query[i] = 1f;
      store.recall(SCOPE, query, 10, MemoryFilter.any(), LATER).forEach(r -> recalled.add(r.id()));
    }
    assertThat(recalled).contains("oceania~" + plan.id()).doesNotContain("asia", "oceania");

    var lines = journalLines().subList(journalled, journalLines().size());
    assertThat(lines)
        .extracting(AdmissionJournal.Entry::outcome)
        .containsExactly(
            AdmissionJournal.Outcome.RETIRED,
            AdmissionJournal.Outcome.ADMITTED,
            AdmissionJournal.Outcome.RETIRED,
            AdmissionJournal.Outcome.ADMITTED,
            AdmissionJournal.Outcome.SUPERSEDED);
    assertThat(lines).allMatch(e -> e.detail().contains("predicate consolidation " + plan.id()));
    assertThat(lines)
        .allMatch(e -> e.authority().equals(Optional.of(WriteAuthority.CONSOLIDATION)));
    // Nothing left to propose: the re-keyed originals take no further part.
    assertThat(propose().isEmpty()).isTrue();
  }

  @Test
  void revertingRestoresTheCurrentViewAndIsJournalled() {
    claim("a", "bengaluru", "location", "Bengaluru is in Asia.", T0);
    claim("c", "bengaluru", "located-in", "Bengaluru is in Europe.", T1);
    claim("b", "bengaluru", "location", "Bengaluru is in Oceania.", T2);
    var believedBefore = believed(LATER);
    var historyBefore = believed(T1);
    var plan = propose();
    store.applyPredicateConsolidation(plan, "operator", WriteAuthority.CONSOLIDATION, NOW);
    assertThat(believed(LATER))
        .containsExactly(List.of("bengaluru", "location", "Bengaluru is in Oceania."));
    var journalled = journalLines().size();

    var reverted =
        store.revertPredicateConsolidation(
            SCOPE, plan.id(), "operator", WriteAuthority.CONSOLIDATION, LATER);

    assertThat(reverted.versions()).hasSize(3);
    assertThat(believed(LATER.plusSeconds(1))).isEqualTo(believedBefore);
    assertThat(believed(T1)).isEqualTo(historyBefore);
    var lines = journalLines().subList(journalled, journalLines().size());
    assertThat(lines).hasSize(6);
    assertThat(lines).allMatch(e -> e.detail().contains(plan.id() + " reverted"));
    // Reverting twice reverts nothing; the signal still proposes the same merge.
    assertThat(
            store
                .revertPredicateConsolidation(
                    SCOPE, plan.id(), "operator", WriteAuthority.CONSOLIDATION, LATER)
                .versions())
        .isEmpty();
    assertThat(propose().merges()).isEqualTo(plan.merges());
  }

  @Test
  void aScopeWhosePolicyForbidsTheAuthorityRefusesAndJournalsTheRefusal() throws IOException {
    bengaluru();
    store.writePolicies(WritePolicies.of(WritePolicy.of("ALL", "HUMAN"), Map.of()));
    var plan = propose();
    var before = snapshot();
    before.remove("<journal>");

    assertThatThrownBy(
            () ->
                store.applyPredicateConsolidation(
                    plan, "operator", WriteAuthority.CONSOLIDATION, NOW))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("may not re-key");

    var after = snapshot();
    after.remove("<journal>");
    assertThat(after).isEqualTo(before);
    assertThat(journalLines().getLast().outcome()).isEqualTo(AdmissionJournal.Outcome.REFUSED);
  }

  /**
   * #53's test-first item: the gate's decision and its evidence go to the journal. Applying a plan
   * the object-domain signal proposed journals, on every line it writes, the signal that decided
   * the merge (with its threshold) and the evidence: each member's counts and the object overlap of
   * every pair the signal linked directly, read from the same segment the plan's fingerprint
   * covers.
   */
  @Test
  void applyingADomainAgreementPlanJournalsTheGateAndItsEvidenceOnEveryLine() {
    claim("asia", "bengaluru", "location", "Asia", "Bengaluru is in Asia.", T0);
    claim("delhi", "delhi", "location", "Asia", "Delhi is in Asia.", T0);
    claim("oceania", "bengaluru", "located-in", "Oceania", "Bengaluru is in Oceania.", T1);
    claim("chennai", "chennai", "located-in", "Asia", "Chennai is in Asia.", T1);
    // Different object domains: the gate keeps them apart however alike the names read.
    claim("founder", "acme", "founded-by", "Ada", "Acme was founded by Ada.", T0);
    claim("place", "acme", "founded-in", "Leeds", "Acme was founded in Leeds.", T0);
    var plan = store.proposePredicateConsolidationByDomainAgreement(SCOPE, 0.5);
    assertThat(plan.merges()).hasSize(1);
    assertThat(plan.merges().getFirst().members())
        .extracting(PredicateConsolidationPlan.Member::predicate)
        .containsExactlyInAnyOrder("location", "located-in");
    var journalled = journalLines().size();

    store.applyPredicateConsolidation(plan, "operator", WriteAuthority.CONSOLIDATION, NOW);

    var lines = journalLines().subList(journalled, journalLines().size());
    assertThat(lines)
        .extracting(AdmissionJournal.Entry::outcome)
        .contains(
            AdmissionJournal.Outcome.RETIRED,
            AdmissionJournal.Outcome.ADMITTED,
            AdmissionJournal.Outcome.SUPERSEDED);
    assertThat(lines)
        .allSatisfy(
            line ->
                assertThat(line.detail())
                    .contains("signal domain-agreement threshold=0.5")
                    .contains(
                        "merge located-in <- located-in (2 claims, 2 subjects), location (2 claims,"
                            + " 2 subjects)")
                    .contains("objects located-in ~ location 1/2 shared (Jaccard 0.500)"));
  }

  /**
   * The evidence for a three-member merge with unequal counts: members in weight order with their
   * own claim and subject counts (which differ here), and every directly linked pair, each with its
   * shared objects over the union of both domains, not over one side's.
   */
  @Test
  void aThreeMemberMergeJournalsEveryMembersCountsAndEveryDirectPair() {
    // location {asia, europe}: 4 claims over 3 subjects.
    claim("l1", "delhi", "location", "Asia", "Delhi is in Asia.", T0);
    claim("l2", "delhi", "location", "Asia", "Delhi is still in Asia.", T1);
    claim("l3", "paris", "location", "Europe", "Paris is in Europe.", T0);
    claim("l4", "tokyo", "location", "Asia", "Tokyo is in Asia.", T0);
    // located-in {asia, europe, africa}: 3 claims, 3 subjects.
    claim("i1", "lima", "located-in", "Asia", "Lima is in Asia.", T0);
    claim("i2", "rome", "located-in", "Europe", "Rome is in Europe.", T0);
    claim("i3", "cairo", "located-in", "Africa", "Cairo is in Africa.", T0);
    // area {africa}: 1 claim. Linked to located-in at 1/3, not to location at all (0/3).
    claim("a1", "lagos", "area", "Africa", "Lagos is in Africa.", T0);
    var plan = store.proposePredicateConsolidationByDomainAgreement(SCOPE, 0.3);
    assertThat(plan.merges()).hasSize(1);
    var journalled = journalLines().size();

    store.applyPredicateConsolidation(plan, "operator", WriteAuthority.CONSOLIDATION, NOW);

    var lines = journalLines().subList(journalled, journalLines().size());
    assertThat(lines).isNotEmpty();
    assertThat(lines)
        .allSatisfy(
            line ->
                assertThat(line.detail())
                    .contains(
                        "; signal domain-agreement threshold=0.3; merge location <- location (4"
                            + " claims, 3 subjects), located-in (3 claims, 3 subjects), area (1"
                            + " claims, 1 subjects); objects area ~ located-in 1/3 shared (Jaccard"
                            + " 0.333), located-in ~ location 2/3 shared (Jaccard 0.667)"));
  }

  @Test
  void aStalePlanJournalsTheSignalThatProposedIt() {
    bengaluru();
    var plan = propose();
    claim("later", "delhi", "located-in", "Delhi is in India.", T2);

    assertThatThrownBy(
            () ->
                store.applyPredicateConsolidation(
                    plan, "operator", WriteAuthority.CONSOLIDATION, NOW))
        .isInstanceOf(StaleWriteException.class);

    assertThat(journalLines().getLast().detail()).contains("signal vocabulary:test");
  }
}
