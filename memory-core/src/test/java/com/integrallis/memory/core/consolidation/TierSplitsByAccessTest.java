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
import com.integrallis.memory.api.security.AccessPolicy;
import com.integrallis.memory.api.security.Visibility;
import com.integrallis.memory.api.temporal.InvalidationClaim;
import com.integrallis.memory.api.temporal.InvalidationReason;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * Owner decision on #630: the tier condenses only records that share one access policy, at every
 * level, as compaction folds do after #627. A segment's ordinary episodes and one owner-private
 * episode used to meet in sections, arcs and a global no one could read (#628); split by access,
 * the segment's summaries stay readable by the segment, the private episode is condensed only with
 * records of its own policy, and no summary is readable more widely than any record it restates.
 * Over a real store, with a verbatim summariser.
 */
class TierSplitsByAccessTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final AccessPolicy PLANNER = AccessPolicy.ownedBy("planner");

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

  private final Summarizer verbatim = (texts, instruction) -> String.join("\n", texts);

  private final MemoryStore store =
      new MemoryStore(
          new InMemoryDocumentStore(),
          new BruteForceVectorIndex(256),
          new Bm25TextIndex(),
          RetrievalSettings.defaults());

  private Consolidation tier = tier();

  private Consolidation tier() {
    return Consolidation.over(store, verbatim, EMBEDDER, SCOPE, 2, 2, "consolidation");
  }

  @AfterEach
  void tearDown() {
    store.close();
  }

  private static final String[] TOPICS = {
    "kayaking on the lake", "baking sourdough bread", "a chess tournament", "repairing the bicycle",
    "planting tomatoes", "a jazz concert", "painting the fence", "learning Portuguese verbs",
    "a museum visit", "fixing the dishwasher"
  };

  private int topic;

  private void episode(String id, AccessPolicy access, String session, int second) {
    var metadata = new LinkedHashMap<String, String>();
    if (session != null) {
      metadata.put(Consolidation.SESSION_ID_KEY, session);
    }
    var content = "Jordan spent the afternoon on " + TOPICS[topic++ % TOPICS.length] + " " + id;
    var at = T0.plusSeconds(second);
    var decision =
        store.admit(
            MemoryRecord.create(id, SCOPE, MemoryType.EPISODIC, content, metadata, at)
                .withAccess(access),
            EMBEDDER.embed(content),
            AdmissionSettings.defaults(),
            MemoryGovernor.none(),
            at,
            MemoryStore.CandidateAccess.system("test: writes the engine directly"));
    assertThat(decision).isInstanceOf(AdmissionDecision.Admitted.class);
    tier.onAdmission(decision, at);
  }

  private void segmentWithOnePrivateEpisode() {
    episode("d1", AccessPolicy.defaults(), null, 1);
    episode("d2", AccessPolicy.defaults(), null, 2);
    episode("p1", PLANNER, null, 3);
    episode("d3", AccessPolicy.defaults(), null, 4);
    episode("d4", AccessPolicy.defaults(), null, 5);
    episode("d5", AccessPolicy.defaults(), null, 6);
    tier.flush(T0.plusSeconds(10));
  }

  private List<MemoryRecord> currentSummaries() {
    return store.records(SCOPE).stream()
        .filter(r -> r.typeId().startsWith("summary."))
        .filter(r -> r.validity().isOpenValidity() && r.validity().isCurrentRecord())
        .toList();
  }

  /** The source records a summary restates, through sections and arcs. */
  private List<MemoryRecord> leaves(MemoryRecord summary) {
    var out = new ArrayList<MemoryRecord>();
    for (var id : summary.metadata().getOrDefault(Consolidation.DERIVED_FROM_KEY, "").split(",")) {
      var record = store.get(SCOPE, id).orElseThrow();
      if (record.typeId().startsWith("summary.")) {
        out.addAll(leaves(record));
      } else {
        out.add(record);
      }
    }
    return out;
  }

  private static AccessPolicy groupOf(MemoryRecord record) {
    return AccessPolicy.group(record.access(), SCOPE.scopeId());
  }

  /** Every current summary restates one access group and carries exactly that group's access. */
  private void assertEveryLevelIsOneAccessGroupAndReadable() {
    var summaries = currentSummaries();
    assertThat(summaries).isNotEmpty();
    for (var summary : summaries) {
      var leaves = leaves(summary);
      assertThat(leaves.stream().map(TierSplitsByAccessTest::groupOf).distinct())
          .as("access groups under " + summary.id())
          .hasSize(1);
      // Admits exactly who the meet of its leaves admits: a section carries that meet, an arc or a
      // global its lane's group, the same audience in its one encoding (#633).
      assertThat(AccessPolicy.group(summary.access(), SCOPE.scopeId()))
          .as(summary.id())
          .isEqualTo(
              AccessPolicy.group(
                  AccessPolicy.narrowest(
                      leaves.stream().map(MemoryRecord::access).toList(), SCOPE.scopeId()),
                  SCOPE.scopeId()));
      assertThat(summary.access().admitsNoOne()).as(summary.id()).isFalse();
    }
  }

  @Test
  void aPrivateEpisodeAmongSegmentOnesLeavesEveryLevelReadable() {
    segmentWithOnePrivateEpisode();

    assertEveryLevelIsOneAccessGroupAndReadable();
    var globals =
        currentSummaries().stream()
            .filter(r -> r.typeId().equals(Consolidation.GLOBAL_TYPE))
            .toList();
    assertThat(globals)
        .as("one global per access group")
        .extracting(r -> r.access().visibility())
        .containsExactlyInAnyOrder(Visibility.SEGMENT, Visibility.PRIVATE);
    var segmentGlobal =
        globals.stream().filter(r -> r.access().visibility() == Visibility.SEGMENT).findFirst();
    assertThat(segmentGlobal.orElseThrow().content())
        .contains("d1", "d2", "d3", "d4", "d5")
        .doesNotContain("p1");
  }

  @Test
  void retiringASourceReDerivesWithinItsAccessGroup() {
    segmentWithOnePrivateEpisode();
    var at = T0.plusSeconds(20);
    assertThat(
            store.invalidate(
                SCOPE, "d1", InvalidationClaim.of(at, InvalidationReason.RETRACTED, "test", at)))
        .isTrue();

    tier.onSourcesRetired(List.of("d1"), at);

    assertEveryLevelIsOneAccessGroupAndReadable();
    assertThat(currentSummaries())
        .noneMatch(r -> leaves(r).stream().anyMatch(l -> l.id().equals("d1")));
  }

  @Test
  void aSecondFlushAndARestartedTierWriteNothingNew() {
    segmentWithOnePrivateEpisode();
    var before = store.records(SCOPE).size();

    tier.flush(T0.plusSeconds(30));
    tier = tier();
    tier.flush(T0.plusSeconds(40));

    assertThat(store.records(SCOPE)).hasSize(before);
    assertEveryLevelIsOneAccessGroupAndReadable();
  }

  @Test
  void underSessionOrderASectionKeepsToOneSessionAndOneAccessGroup() {
    tier.order(Consolidation.Order.SESSION);
    episode("a1", AccessPolicy.defaults(), "A", 1);
    episode("p1", PLANNER, "A", 2);
    episode("a2", AccessPolicy.defaults(), "A", 3);
    episode("b1", AccessPolicy.defaults(), "B", 4);
    episode("p2", PLANNER, "A", 5);
    episode("a3", AccessPolicy.defaults(), "A", 6);
    tier.flush(T0.plusSeconds(10));

    assertEveryLevelIsOneAccessGroupAndReadable();
    var sections =
        currentSummaries().stream()
            .filter(r -> r.typeId().equals(Consolidation.SECTION_TYPE))
            .toList();
    for (var section : sections) {
      var leaves = leaves(section);
      assertThat(leaves).as(section.id()).hasSizeLessThanOrEqualTo(2);
      assertThat(leaves.stream().map(Consolidation::sessionOf).distinct())
          .as(section.id())
          .hasSize(1);
    }
  }

  private void storeOnly(String id, AccessPolicy access, int second) {
    var content = "Jordan spent the afternoon on " + TOPICS[topic++ % TOPICS.length] + " " + id;
    var at = T0.plusSeconds(second);
    store.admit(
        MemoryRecord.create(id, SCOPE, MemoryType.EPISODIC, content, Map.of(), at)
            .withAccess(access),
        EMBEDDER.embed(content),
        AdmissionSettings.defaults(),
        MemoryGovernor.none(),
        at,
        MemoryStore.CandidateAccess.system("test: writes the engine directly"));
  }

  private void legacySummary(String id, String type, String level, List<String> from, int second) {
    var accesses =
        from.stream().map(source -> store.get(SCOPE, source).orElseThrow().access()).toList();
    legacySummary(id, type, level, from, second, AccessPolicy.narrowest(accesses, SCOPE.scopeId()));
  }

  /** A summary as a tier from before #630 wrote it, with the access that tier gave it. */
  private void legacySummary(
      String id, String type, String level, List<String> from, int second, AccessPolicy access) {
    var at = T0.plusSeconds(second);
    var content = type + " over " + String.join(" ", from);
    store.admit(
        MemoryRecord.create(
                id,
                SCOPE,
                type,
                content,
                Map.of(
                    Consolidation.DERIVED_FROM_KEY,
                    String.join(",", from),
                    Consolidation.LEVEL_KEY,
                    level),
                at)
            .withAccess(access),
        EMBEDDER.embed(content),
        AdmissionSettings.defaults().withoutSemanticDedup(),
        MemoryGovernor.none(),
        at,
        MemoryStore.CandidateAccess.system("test: a tier from before #630 wrote these"));
  }

  @Test
  void aMixedSectionFromBeforeTheSplitIsRetiredAndItsSourcesCondensedWithTheirOwnGroup() {
    storeOnly("d1", AccessPolicy.defaults(), 1);
    storeOnly("d2", AccessPolicy.defaults(), 2);
    storeOnly("d3", AccessPolicy.defaults(), 3);
    storeOnly("p1", PLANNER, 4);
    legacySummary("sum-s1", Consolidation.SECTION_TYPE, "1", List.of("d1", "d2", "d3", "p1"), 5);
    legacySummary("sum-a1", Consolidation.ARC_TYPE, "2", List.of("sum-s1"), 6);
    legacySummary("sum-g1-1", Consolidation.GLOBAL_TYPE, "3", List.of("sum-a1"), 7);
    assertThat(store.get(SCOPE, "sum-s1").orElseThrow().access().admitsNoOne()).isTrue();
    tier = tier();
    var at = T0.plusSeconds(20);
    store.invalidate(
        SCOPE, "d1", InvalidationClaim.of(at, InvalidationReason.RETRACTED, "test", at));

    tier.onSourcesRetired(List.of("d1"), at);
    tier.flush(at.plusSeconds(1));

    assertEveryLevelIsOneAccessGroupAndReadable();
    assertThat(currentSummaries())
        .extracting(MemoryRecord::id)
        .doesNotContain("sum-s1", "sum-a1", "sum-g1-1");
    var condensed =
        currentSummaries().stream()
            .filter(r -> r.typeId().equals(Consolidation.SECTION_TYPE))
            .flatMap(r -> leaves(r).stream())
            .map(MemoryRecord::id)
            .toList();
    assertThat(condensed).containsExactlyInAnyOrder("d2", "d3", "p1");
  }

  @Test
  void aMixedArcFromBeforeTheSplitIsRetiredAndItsSectionsArcedWithTheirOwnGroup() {
    storeOnly("d1", AccessPolicy.defaults(), 1);
    storeOnly("d2", AccessPolicy.defaults(), 2);
    storeOnly("d3", AccessPolicy.defaults(), 3);
    storeOnly("p1", PLANNER, 4);
    storeOnly("p2", PLANNER, 5);
    legacySummary("sum-s1", Consolidation.SECTION_TYPE, "1", List.of("d1", "d2", "d3"), 6);
    legacySummary("sum-s2", Consolidation.SECTION_TYPE, "1", List.of("p1", "p2"), 7);
    legacySummary("sum-a1", Consolidation.ARC_TYPE, "2", List.of("sum-s1", "sum-s2"), 8);
    legacySummary("sum-g1-2", Consolidation.GLOBAL_TYPE, "3", List.of("sum-a1"), 9);
    assertThat(store.get(SCOPE, "sum-a1").orElseThrow().access().admitsNoOne()).isTrue();
    tier = tier();
    var at = T0.plusSeconds(20);
    store.invalidate(
        SCOPE, "d1", InvalidationClaim.of(at, InvalidationReason.RETRACTED, "test", at));

    tier.onSourcesRetired(List.of("d1"), at);
    tier.flush(at.plusSeconds(1));

    assertEveryLevelIsOneAccessGroupAndReadable();
    assertThat(currentSummaries())
        .extracting(MemoryRecord::id)
        .doesNotContain("sum-s1", "sum-a1", "sum-g1-2")
        .contains("sum-s2");
  }

  private List<MemoryRecord> current(String type) {
    return currentSummaries().stream().filter(r -> r.typeId().equals(type)).toList();
  }

  private java.util.Set<String> leafIds(MemoryRecord summary) {
    var ids = new java.util.TreeSet<String>();
    leaves(summary).forEach(leaf -> ids.add(leaf.id()));
    return ids;
  }

  @Test
  void summariesAMainTierWroteWithTheOldMeetAreSweptAtStartAndCondensedWithinTheirGroups() {
    // Review 2 of #630 (F2, probe E2): main's meet gave SEGMENT + PRIVATE(planner) the policy
    // PRIVATE(planner). Filed by that access, such a section kept restating the segment's d1-d3
    // as the planner's, and the segment's global never covered them.
    storeOnly("d1", AccessPolicy.defaults(), 1);
    storeOnly("d2", AccessPolicy.defaults(), 2);
    storeOnly("d3", AccessPolicy.defaults(), 3);
    storeOnly("p1", PLANNER, 4);
    legacySummary(
        "sum-s1", Consolidation.SECTION_TYPE, "1", List.of("d1", "d2", "d3", "p1"), 5, PLANNER);
    legacySummary("sum-a1", Consolidation.ARC_TYPE, "2", List.of("sum-s1"), 6, PLANNER);
    legacySummary("sum-g1-1", Consolidation.GLOBAL_TYPE, "3", List.of("sum-a1"), 7, PLANNER);
    tier = tier();
    episode("d4", AccessPolicy.defaults(), null, 10);
    episode("d5", AccessPolicy.defaults(), null, 11);
    episode("p2", PLANNER, null, 12);
    episode("p3", PLANNER, null, 13);
    tier.flush(T0.plusSeconds(20));

    assertEveryLevelIsOneAccessGroupAndReadable();
    assertThat(currentSummaries())
        .extracting(MemoryRecord::id)
        .doesNotContain("sum-s1", "sum-a1", "sum-g1-1");
    var globals = current(Consolidation.GLOBAL_TYPE);
    assertThat(globals)
        .filteredOn(g -> g.access().equals(AccessPolicy.defaults()))
        .singleElement()
        .satisfies(g -> assertThat(leafIds(g)).containsExactly("d1", "d2", "d3", "d4", "d5"));
    assertThat(globals)
        .filteredOn(g -> g.access().equals(PLANNER))
        .singleElement()
        .satisfies(g -> assertThat(leafIds(g)).containsExactly("p1", "p2", "p3"));
  }

  @Test
  void sourcesASweptSectionHeldArePendingInArrivalOrderAndAFullSectionIsCondensedAtOnce() {
    // Review 2 of #630 (E5): what a retired legacy summary held goes back pending in its place in
    // arrival order, and a full section waiting is condensed at the next offer, not after it.
    storeOnly("d1", AccessPolicy.defaults(), 1);
    storeOnly("d2", AccessPolicy.defaults(), 2);
    storeOnly("p1", PLANNER, 3);
    legacySummary("sum-s1", Consolidation.SECTION_TYPE, "1", List.of("d1", "d2", "p1"), 4, PLANNER);
    tier = tier();

    episode("d9", AccessPolicy.defaults(), null, 10);

    assertThat(current(Consolidation.SECTION_TYPE))
        .extracting(this::leafIds)
        .contains(new java.util.TreeSet<>(List.of("d1", "d2")));
    assertThat(currentSummaries()).extracting(MemoryRecord::id).doesNotContain("sum-s1");
  }

  @Test
  void aTenantPolicyWithGrantsStaysOneGroupAcrossARestart() {
    // Review 2 of #630 (F1, probe E6): the lane key was narrowest([a]) and a summary's access
    // narrowest([a, a]); for TENANT with grants they differed, so a restarted tier filed the group
    // in two lanes: two arcs and two globals where one of each belonged.
    var access =
        new AccessPolicy(
            Visibility.TENANT,
            com.integrallis.memory.api.security.Sensitivity.INTERNAL,
            java.util.Optional.empty(),
            List.of(
                new com.integrallis.memory.api.security.AccessGrant(
                    "kim", java.util.Set.of(com.integrallis.memory.api.security.Permission.READ))));
    episode("t1", access, null, 1);
    episode("t2", access, null, 2);
    episode("t3", access, null, 3);
    tier = tier();
    episode("t4", access, null, 4);
    tier.flush(T0.plusSeconds(10));

    assertThat(current(Consolidation.ARC_TYPE)).hasSize(1);
    assertThat(current(Consolidation.GLOBAL_TYPE)).hasSize(1);
    var at = T0.plusSeconds(20);
    store.invalidate(
        SCOPE, "t1", InvalidationClaim.of(at, InvalidationReason.RETRACTED, "test", at));
    tier = tier();
    tier.onSourcesRetired(List.of("t1"), at);

    assertThat(current(Consolidation.ARC_TYPE)).hasSize(1);
    assertThat(current(Consolidation.GLOBAL_TYPE)).hasSize(1);
    assertThat(leafIds(current(Consolidation.GLOBAL_TYPE).getFirst()))
        .containsExactly("t2", "t3", "t4");
  }

  @Test
  void twoPoliciesAdmittingTheSameReaderShareOneLane() {
    // #633 item 6: owned by kim, and shared with a grant giving kim everything, admit exactly kim.
    // Filed under narrowest([a]) they were two lanes: two sections, arcs and globals for one
    // reader.
    var owned = AccessPolicy.ownedBy("kim");
    var granted =
        new AccessPolicy(
            Visibility.SHARED,
            com.integrallis.memory.api.security.Sensitivity.INTERNAL,
            java.util.Optional.empty(),
            List.of(
                new com.integrallis.memory.api.security.AccessGrant(
                    "kim",
                    java.util.EnumSet.allOf(
                        com.integrallis.memory.api.security.Permission.class))));
    episode("k1", owned, null, 1);
    episode("k2", granted, null, 2);
    episode("k3", owned, null, 3);
    episode("k4", granted, null, 4);
    tier.flush(T0.plusSeconds(10));

    assertThat(current(Consolidation.SECTION_TYPE))
        .extracting(this::leafIds)
        .containsExactlyInAnyOrder(java.util.Set.of("k1", "k2"), java.util.Set.of("k3", "k4"));
    assertThat(current(Consolidation.ARC_TYPE)).hasSize(1);
    assertThat(current(Consolidation.GLOBAL_TYPE)).hasSize(1);
    assertThat(tier().globalSummaryId())
        .as("a restarted tier files them in one lane too")
        .isEqualTo(current(Consolidation.GLOBAL_TYPE).getFirst().id());
  }

  @ParameterizedTest
  @CsvSource({"alpha:beta, alpha_beta", "α, _"})
  void agentsWhoseSummaryPrefixesCollideKeepSeparateHierarchies(String first, String second) {
    var firstScope = SCOPE.withAgent(first);
    var secondScope = SCOPE.withAgent(second);
    var firstTier = Consolidation.over(store, verbatim, EMBEDDER, firstScope, 2, 2, first);
    tier = firstTier;
    for (int i = 1; i <= 4; i++) {
      episode("b" + i, AccessPolicy.defaults(), null, i);
    }
    var firstGlobal = firstTier.globalSummaryId();
    assertThat(firstGlobal).isNotNull();

    tier = Consolidation.over(store, verbatim, EMBEDDER, secondScope, 2, 2, second);
    assertThat(tier.globalSummaryId())
        .as("a colliding id prefix does not make the first agent's global ours")
        .isNull();
    for (int i = 1; i <= 4; i++) {
      episode("a" + i, AccessPolicy.defaults(), null, 10 + i);
    }
    var secondGlobal = tier.globalSummaryId();
    assertThat(secondGlobal).isNotNull().isNotEqualTo(firstGlobal);
    assertThat(store.get(SCOPE, firstGlobal).orElseThrow().validity().isOpenValidity()).isTrue();
    assertThat(leafIds(store.get(SCOPE, secondGlobal).orElseThrow()))
        .containsExactlyInAnyOrder("a1", "a2", "a3", "a4");
    assertThat(
            Consolidation.over(store, verbatim, EMBEDDER, firstScope, 2, 2, first)
                .globalSummaryId())
        .isEqualTo(firstGlobal);
    assertThat(
            Consolidation.over(store, verbatim, EMBEDDER, secondScope, 2, 2, second)
                .globalSummaryId())
        .isEqualTo(secondGlobal);
  }

  @Test
  void aTierLeavesAnotherTiersSummariesAloneOverASharedSegment() {
    // #633 item 5: two library tiers over one segment, with no agent privacy to keep their views
    // apart. A tier built over a store holding the other's summaries filed them in its own lanes,
    // swept the ones it judged wider than their sources, and superseded the other's global with its
    // own while the other still held it. A tier now reads only the summaries in its own id
    // namespace; what another tier condensed is not pending in it either.
    var beta = Consolidation.over(store, verbatim, EMBEDDER, SCOPE.withAgent("beta"), 2, 2, "beta");
    tier = beta;
    episode("b1", AccessPolicy.defaults(), null, 1);
    episode("b2", AccessPolicy.defaults(), null, 2);
    episode("b3", AccessPolicy.defaults(), null, 3);
    episode("b4", AccessPolicy.defaults(), null, 4);
    storeOnly("x1", LEE, 5);
    // A summary beta wrote before the split, wider than its sources: a leak whoever holds it, so
    // alpha sweeps it (review of #646).
    legacySummary(
        "sum-beta-s9",
        Consolidation.SECTION_TYPE,
        "1",
        List.of("b1", "x1"),
        6,
        AccessPolicy.defaults());
    var betaGlobal = beta.globalSummaryId();
    assertThat(betaGlobal).startsWith("sum-beta-g");

    tier = Consolidation.over(store, verbatim, EMBEDDER, SCOPE.withAgent("alpha"), 2, 2, "alpha");
    episode("a1", AccessPolicy.defaults(), null, 11);
    episode("a2", AccessPolicy.defaults(), null, 12);
    episode("a3", AccessPolicy.defaults(), null, 13);
    episode("a4", AccessPolicy.defaults(), null, 14);
    tier.flush(T0.plusSeconds(20));

    var global = store.get(SCOPE, betaGlobal).orElseThrow();
    assertThat(global.validity().isOpenValidity() && global.validity().isCurrentRecord())
        .as(betaGlobal + " is still beta's, and current")
        .isTrue();
    var wide = store.get(SCOPE, "sum-beta-s9").orElseThrow();
    assertThat(wide.validity().isOpenValidity() && wide.validity().isCurrentRecord())
        .as("beta's wide summary is swept")
        .isFalse();
    var alphaWrote =
        currentSummaries().stream()
            .map(MemoryRecord::id)
            .filter(id -> id.startsWith("sum-alpha-"))
            .toList();
    assertThat(alphaWrote).isNotEmpty();
    assertThat(
            currentSummaries().stream()
                .filter(summary -> summary.id().startsWith("sum-alpha-"))
                .flatMap(summary -> leafIds(summary).stream()))
        .as("alpha condenses nothing beta's sections already hold")
        .doesNotContain("b1", "b2", "b3", "b4");
    assertThat(tier.globalSummaryId()).startsWith("sum-alpha-g");
  }

  @Test
  void aSummaryOutsideTheTiersNamespaceWiderThanItsSourcesIsStillSwept() {
    // Review of #646: the namespace filter left another namespace's summary current whatever its
    // width, and its sources condensed. With agent privacy turned off the segment tier sees the
    // agent tiers' old summaries, and a store from before #477 holds other ids; a summary over a
    // segment episode and PLANNER's private one, stored at the default policy, kept serving the
    // private text to the segment. It is swept whoever wrote it, and what it held is condensed
    // again within its own groups.
    storeOnly("d1", AccessPolicy.defaults(), 1);
    storeOnly("d2", AccessPolicy.defaults(), 2);
    storeOnly("d3", AccessPolicy.defaults(), 3);
    storeOnly("p1", PLANNER, 4);
    legacySummary(
        "sum-alpha-s1",
        Consolidation.SECTION_TYPE,
        "1",
        List.of("d1", "p1"),
        5,
        AccessPolicy.defaults());

    tier = tier();
    tier.flush(T0.plusSeconds(10));

    var swept = store.get(SCOPE, "sum-alpha-s1").orElseThrow();
    assertThat(swept.validity().isOpenValidity() && swept.validity().isCurrentRecord())
        .as("swept")
        .isFalse();
    assertThat(currentSummaries().stream().flatMap(summary -> leafIds(summary).stream()))
        .as("what it held is condensed again")
        .contains("d1", "p1");
    assertEveryLevelIsOneAccessGroupAndReadable();
  }

  @Test
  void theGlobalSummaryIdIsTheSegmentsAndTheSameAfterARestart() {
    // Review 2 of #630 (F4, probe E1): the lanes were ordered by whichever group a pending source
    // was read first, so globalSummaryId() changed across a restart.
    episode("d1", AccessPolicy.defaults(), null, 1);
    episode("d2", AccessPolicy.defaults(), null, 2);
    episode("q1", AccessPolicy.ownedBy("jordan"), null, 3);
    episode("q2", AccessPolicy.ownedBy("jordan"), null, 4);
    tier.flush(T0.plusSeconds(5));
    episode("q3", AccessPolicy.ownedBy("jordan"), null, 6);
    var before = tier.globalSummaryId();

    var after = tier().globalSummaryId();

    assertThat(after).isEqualTo(before);
    assertThat(store.get(SCOPE, before).orElseThrow().access()).isEqualTo(AccessPolicy.defaults());
  }

  @Test
  void aSectionOfOneGroupStoredWiderThanItsSourcesIsSweptAndOneStoredNarrowerIsKept() {
    // Review 2 of #630 (F2): a summary readable more widely than the group it condenses is swept;
    // one stored narrower (its own text raised its sensitivity, as the PII policy does) is kept,
    // filed under its sources' group, so a restart does not condense it again every time.
    storeOnly("p1", PLANNER, 1);
    storeOnly("p2", PLANNER, 2);
    storeOnly("p3", PLANNER, 3);
    storeOnly("p4", PLANNER, 4);
    legacySummary(
        "sum-s1", Consolidation.SECTION_TYPE, "1", List.of("p1", "p2"), 5, AccessPolicy.defaults());
    legacySummary(
        "sum-s2",
        Consolidation.SECTION_TYPE,
        "1",
        List.of("p3", "p4"),
        6,
        PLANNER.withSensitivity(com.integrallis.memory.api.security.Sensitivity.CONFIDENTIAL));
    tier = tier();
    var before = store.records(SCOPE).size();

    tier = tier();

    assertThat(currentSummaries()).extracting(MemoryRecord::id).containsExactly("sum-s2");
    assertThat(store.records(SCOPE)).hasSize(before);
    tier.flush(T0.plusSeconds(10));
    var sections = current(Consolidation.SECTION_TYPE);
    assertThat(sections).extracting(MemoryRecord::id).contains("sum-s2");
    assertThat(sections)
        .filteredOn(r -> !r.id().equals("sum-s2"))
        .singleElement()
        .satisfies(
            r -> {
              assertThat(leafIds(r)).containsExactly("p1", "p2");
              assertThat(r.access()).isEqualTo(PLANNER);
            });
  }

  /**
   * A tier over the store whose backend throws at the {@code crashAt}-th invalidation (0-based).
   */
  private Consolidation tierCrashingAt(int crashAt) {
    var invalidations = new java.util.concurrent.atomic.AtomicInteger();
    var backend =
        new Consolidation.Backend() {
          @Override
          public java.util.Optional<MemoryRecord> get(String id) {
            return store.get(SCOPE, id);
          }

          @Override
          public long erasureEpoch() {
            return store.erasureEpoch(SCOPE);
          }

          @Override
          public String admit(MemoryRecord record, long readEpoch) {
            store.admit(
                record,
                EMBEDDER.embed(record.content()),
                AdmissionSettings.defaults(),
                MemoryGovernor.none(),
                record.validity().recordedAt(),
                readEpoch,
                MemoryStore.CandidateAccess.system("test: the tier's own summaries"));
            return record.id();
          }

          @Override
          public void invalidate(String id, InvalidationClaim claim) {
            if (invalidations.getAndIncrement() == crashAt) {
              throw new IllegalStateException("crashed before invalidating " + id);
            }
            store.invalidate(SCOPE, id, claim);
          }

          @Override
          public List<MemoryRecord> records() {
            return store.records(SCOPE);
          }
        };
    return new Consolidation(backend, verbatim, SCOPE, 2, 2, "consolidation");
  }

  private static final AccessPolicy LEE =
      new AccessPolicy(
          Visibility.SHARED,
          com.integrallis.memory.api.security.Sensitivity.INTERNAL,
          java.util.Optional.empty(),
          List.of(
              new com.integrallis.memory.api.security.AccessGrant(
                  "lee",
                  java.util.EnumSet.allOf(com.integrallis.memory.api.security.Permission.class))));

  @Test
  void aSweepThatStopsPartWayIsFinishedAtTheNextStartAndLeavesNothingWiderCurrent() {
    // Review 3 of #630 (F1): main's meet gave SEGMENT + SHARED(lee) the policy SHARED(lee). A
    // sweep that threw after retiring the section left the arc and global over it current, and a
    // later start filed them under their own access, since their member was no longer current:
    // lee kept reading d1 and d2 through them for good.
    storeOnly("d1", AccessPolicy.defaults(), 1);
    storeOnly("d2", AccessPolicy.defaults(), 2);
    storeOnly("x1", LEE, 3);
    legacySummary("sum-s1", Consolidation.SECTION_TYPE, "1", List.of("d1", "d2", "x1"), 4, LEE);
    legacySummary("sum-a1", Consolidation.ARC_TYPE, "2", List.of("sum-s1"), 5, LEE);
    legacySummary("sum-g1-1", Consolidation.GLOBAL_TYPE, "3", List.of("sum-a1"), 6, LEE);
    try {
      tierCrashingAt(1);
    } catch (IllegalStateException crashed) {
      // The start that stopped part way.
    }
    // Retired from the top down, so what stopped part way never leaves a current arc or global
    // over a summary it already retired.
    for (var summary : currentSummaries()) {
      for (var member :
          summary.metadata().getOrDefault(Consolidation.DERIVED_FROM_KEY, "").split(",")) {
        var named = store.get(SCOPE, member).orElseThrow();
        if (named.typeId().startsWith("summary.")) {
          assertThat(named.validity().isOpenValidity())
              .as(summary.id() + " names " + member)
              .isTrue();
        }
      }
    }

    tier = tier();
    tier.flush(T0.plusSeconds(100));
    var at = T0.plusSeconds(200);
    store.invalidate(
        SCOPE, "d1", InvalidationClaim.of(at, InvalidationReason.RETRACTED, "test", at));
    tier.onSourcesRetired(List.of("d1"), at);
    tier = tier();

    assertThat(currentSummaries())
        .extracting(MemoryRecord::id)
        .doesNotContain("sum-s1", "sum-a1", "sum-g1-1");
    assertEveryLevelIsOneAccessGroupAndReadable();
    assertThat(currentSummaries())
        .filteredOn(r -> leafIds(r).contains("d2"))
        .allSatisfy(
            r ->
                assertThat(
                        r.access()
                            .grantAllows(
                                "lee", com.integrallis.memory.api.security.Permission.READ))
                    .isFalse());
  }

  @Test
  void aSweptSummaryClosesAtTheLatestRecordingNotAtAFutureValidFrom() {
    // Review 3 of #630 (F2): the sweep closed a swept summary at the latest recordedAt or validFrom
    // of every record, so one record valid from next year kept it valid, and recalled, until then.
    storeOnly("d1", AccessPolicy.defaults(), 1);
    storeOnly("d2", AccessPolicy.defaults(), 2);
    storeOnly("x1", LEE, 3);
    legacySummary("sum-s1", Consolidation.SECTION_TYPE, "1", List.of("d1", "d2", "x1"), 4, LEE);
    var future = T0.plusSeconds(365L * 86400);
    var content = "A meeting is planned for next year.";
    store.admit(
        MemoryRecord.create("f1", SCOPE, MemoryType.EPISODIC, content, Map.of(), T0.plusSeconds(5))
            .withValidity(
                com.integrallis.memory.api.temporal.TemporalValidity.startingAt(
                    future, T0.plusSeconds(5))),
        EMBEDDER.embed(content),
        AdmissionSettings.defaults(),
        MemoryGovernor.none(),
        T0.plusSeconds(5),
        MemoryStore.CandidateAccess.system("test: writes the engine directly"));

    tier = tier();

    assertThat(store.get(SCOPE, "sum-s1").orElseThrow().validity().isValidAt(T0.plusSeconds(100)))
        .isFalse();
  }

  @Test
  void anArcLeftCurrentOverARetiredMixedSectionIsJudgedByThatSectionsSources() {
    // Review 3 of #630 (F1): a start that stopped part way before this fix retired the section
    // and left the arc and global over it. Judged by current members only, the arc had none and
    // was filed under its own, wider access.
    storeOnly("d1", AccessPolicy.defaults(), 1);
    storeOnly("d2", AccessPolicy.defaults(), 2);
    storeOnly("x1", LEE, 3);
    legacySummary("sum-s1", Consolidation.SECTION_TYPE, "1", List.of("d1", "d2", "x1"), 4, LEE);
    legacySummary("sum-a1", Consolidation.ARC_TYPE, "2", List.of("sum-s1"), 5, LEE);
    legacySummary("sum-g1-1", Consolidation.GLOBAL_TYPE, "3", List.of("sum-a1"), 6, LEE);
    var at = T0.plusSeconds(7);
    store.invalidate(
        SCOPE, "sum-s1", InvalidationClaim.of(at, InvalidationReason.CORRECTED, "tier", at));

    tier = tier();

    assertThat(currentSummaries())
        .extracting(MemoryRecord::id)
        .doesNotContain("sum-a1", "sum-g1-1");
  }
}
