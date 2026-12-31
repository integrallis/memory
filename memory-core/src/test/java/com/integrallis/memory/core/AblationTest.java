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

import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.MemoryGovernor;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.FusionType;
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
            () ->
                new RetrievalSettings(
                    false,
                    false,
                    0.0f,
                    4,
                    60,
                    true,
                    0.8,
                    false,
                    0.7,
                    0.0,
                    0,
                    true,
                    0.0f,
                    1.0,
                    FusionType.RRF,
                    0,
                    0));
  }

  @Test
  void narratingTheExpansionReturnsTheSameEvidenceInOneRecord() {
    // The walk decides WHAT to bring; the rendering decides what it costs. Same claims either way
    // -- measured 33% fewer tokens narrated than listed -- so this switch must change the shape of
    // the result and never its content.
    var chain =
        List.of(
            claim("hop1", "igor-of-kiev", "spouse", "Olga of Kiev", "Igor of Kiev married Olga."),
            claim("hop2", "olga-of-kiev", "death-place", "Rodez", "She died in Rodez."));

    var listed =
        chainRecall(
            RetrievalSettings.defaults()
                .semanticOnly()
                .withGraphHops(2)
                .withNarratedExpansion(false),
            chain);
    var narrated =
        chainRecall(
            RetrievalSettings.defaults()
                .semanticOnly()
                .withGraphHops(2)
                .withNarratedExpansion(true),
            chain);

    assertThat(listed).containsExactly("hop1", "hop2");
    // One synthetic record replaces the walked evidence; what retrieval itself found is untouched.
    assertThat(narrated).hasSize(2).contains("hop1");
    assertThat(narrated.get(1)).startsWith("walk:");
  }

  @Test
  void switchingGraphExpansionOnReachesAHopSimilarityCannotSee() {
    // The shape multi-hop questions actually have: the question names Igor, so the claim about his
    // spouse is retrievable. The claim about where that spouse died is not — the question never
    // says "Olga" — and no amount of over-fetching makes it similar. It is reachable, not similar.
    var chain =
        List.of(
            claim("hop1", "igor-of-kiev", "spouse", "Olga of Kiev", "Igor of Kiev married Olga."),
            claim("hop2", "olga-of-kiev", "death-place", "Rodez", "She died in Rodez."));

    // Narration off: this test is about what the walk REACHES, and the ids are how that is seen.
    // What the evidence then costs to render is a separate switch with its own test.
    var reach = RetrievalSettings.defaults().semanticOnly().withNarratedExpansion(false);
    assertThat(chainRecall(reach, chain)).containsExactly("hop1");
    assertThat(chainRecall(reach.withGraphHops(2), chain)).containsExactly("hop1", "hop2");
  }

  @Test
  void graphExpansionCannotWalkThroughASupersededClaim() {
    // Expansion inherits the store's validity: a retired claim is not an edge, so the walk cannot
    // reach what it used to lead to. This is the property that a maintained side-graph must
    // remember to enforce and a derived one gets by construction.
    var chain =
        List.of(
            claim("hop1", "igor-of-kiev", "spouse", "Olga of Kiev", "Igor of Kiev married Olga."),
            claim("hop2", "olga-of-kiev", "death-place", "Rodez", "She died in Rodez."),
            claim("hop3", "nadia-of-kiev", "death-place", "Pskov", "She died in Pskov."),
            // Later claim on the same (subject, predicate): admission retires "Olga of Kiev".
            claim(
                "hop4", "igor-of-kiev", "spouse", "Nadia of Kiev", "Igor of Kiev married Nadia."));

    var reached =
        chainRecall(
            RetrievalSettings.defaults()
                .semanticOnly()
                .withGraphHops(2)
                .withNarratedExpansion(false),
            chain);

    // Retrieval finds the current spouse; the walk reaches where *she* died. Olga's death claim is
    // still stored and still true, but unreachable — the edge that led to it has been retired.
    assertThat(reached).contains("hop4", "hop3").doesNotContain("hop2");
  }

  private record Claim(String id, String subject, String predicate, String object, String text) {}

  /** The {@code axis}-th basis vector of a {@code dimensions}-dimensional space. */
  private static float[] unit(int axis, int dimensions) {
    var vector = new float[dimensions];
    vector[axis] = 1.0f;
    return vector;
  }

  private static Claim claim(
      String id, String subject, String predicate, String object, String text) {
    return new Claim(id, subject, predicate, object, text);
  }

  /**
   * Recalls a claim chain where only the first hop resembles the query.
   *
   * <p>Only claims about the entity the query names get the query's own vector; every other claim
   * gets an orthogonal one. So anything returned about another entity arrived by walking rather
   * than by ranking, which is the whole assertion.
   */
  private List<String> chainRecall(RetrievalSettings settings, List<Claim> chain) {
    // One dimension per claim plus one for the query. Giving two claims the same vector would make
    // them exact semantic duplicates, and admission would reject the second before the walk ever
    // got a say — the fixture would then be measuring dedup and reporting it as expansion.
    var dimensions = chain.size() + 1;
    try (var store =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(dimensions),
            new Bm25TextIndex(),
            settings)) {
      for (var index = 0; index < chain.size(); index++) {
        var link = chain.get(index);
        // Admitted rather than remembered, and each an hour after the last: supersession is an
        // admission-time decision over ordered claims, so the raw path would not exercise it.
        var at = T0.plus(Duration.ofHours(index));
        store.admit(
            MemoryRecord.create(
                link.id(),
                SCOPE,
                MemoryType.SEMANTIC,
                link.text(),
                Map.of(
                    "subject", link.subject(),
                    "predicate", link.predicate(),
                    "object", link.object()),
                at),
            // Claims about the entity the query names point at the query; every other claim points
            // somewhere orthogonal and unique, so it is unreachable by similarity but distinct.
            unit(link.subject().equals("igor-of-kiev") ? 0 : index + 1, dimensions),
            AdmissionSettings.defaults(),
            MemoryGovernor.none(),
            at,
            com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                "test: writes the engine directly"));
      }
      return store
          .recall(
              SCOPE,
              "who was the spouse of Igor of Kiev",
              unit(0, dimensions),
              1,
              MemoryFilter.any(),
              NOW)
          .stream()
          .map(MemoryRecord::id)
          .toList();
    }
  }

  @Test
  void switchingRecencyOffChangesTheOrderItWouldHaveImposed() {
    // The ids are chosen so the alphabetical tie-break disagrees with the recency ordering.
    // Were they to agree, this test would pass even if the toggle did nothing at all.
    // Recency is off by default since #842, so it is switched on here to be switched off.
    var settings = RetrievalSettings.defaults().semanticOnly().withRecency(0.8);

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

  /**
   * #12: adaptive fusion weights each channel by its own score separation for this query, {@code
   * (top - second) / (top - min)}. Here the semantic channel is nearly flat at the top (A 1.00, D
   * 0.95) while keywords put B clearly first, so adaptive trusts keywords and ranks B first where
   * RRF ranks A first. The switch is observable, and so is the gate, as counts only: the store
   * reports the rule and how many fusions ran, zeroed a channel or found every channel flat, and no
   * score, candidate count or weight of any recall, which belong to whoever recalled (review of
   * #600).
   */
  @Test
  void switchingAdaptiveFusionOnLetsTheSeparatedChannelDecideAndReportsItsGate() {
    var rrf = adaptiveFixture(RetrievalSettings.defaults().withoutRecency());
    var adaptive =
        adaptiveFixture(
            RetrievalSettings.defaults().withoutRecency().withFusionType(FusionType.ADAPTIVE));
    try {
      assertThat(firstFor(rrf)).isEqualTo("A");
      assertThat(firstFor(adaptive)).isEqualTo("B");

      assertThat(rrf.fusionGate()).containsOnly(Map.entry("gate", "off (fusion=rrf)"));
      assertThat(adaptive.fusionGate())
          .containsExactly(
              Map.entry("gate", "separation (top-second)/(top-min) per channel"),
              Map.entry("fusions", "1"),
              Map.entry("channelZeroed", "0"),
              Map.entry("allFlat", "0"));
      assertThat(RetrievalSettings.defaults().withFusionType(FusionType.ADAPTIVE).describe())
          .contains("fusion=adaptive", "gate=separation");
    } finally {
      rrf.close();
      adaptive.close();
    }
  }

  /** A is semantic-first and long; B is keyword-first; D is semantic-second; C matches neither. */
  private MemoryStore adaptiveFixture(RetrievalSettings settings) {
    var store =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(3),
            new Bm25TextIndex(),
            settings);
    store.remember(
        MemoryRecord.create(
            "A",
            SCOPE,
            MemoryType.SEMANTIC,
            "alpha with many other words about the weather and the river",
            Map.of(),
            T0),
        new float[] {1, 0, 0});
    store.remember(
        MemoryRecord.create("B", SCOPE, MemoryType.SEMANTIC, "alpha", Map.of(), T0),
        new float[] {0.9f, 0.4359f, 0});
    store.remember(
        MemoryRecord.create("D", SCOPE, MemoryType.SEMANTIC, "kestrel", Map.of(), T0),
        new float[] {0.95f, 0.3122f, 0});
    store.remember(
        MemoryRecord.create("C", SCOPE, MemoryType.SEMANTIC, "gamma delta", Map.of(), T0),
        new float[] {0, 1, 0});
    return store;
  }

  private static String firstFor(MemoryStore store) {
    return store
        .recall(SCOPE, "alpha", new float[] {1, 0, 0}, 1, MemoryFilter.any(), NOW)
        .getFirst()
        .id();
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

  /** One unresolved conflict, admitted with the review queue (#84) on or off. */
  private List<String> recallAfterAConflict(boolean reviewQueue, List<String> queued) {
    try (var store =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(3),
            null,
            RetrievalSettings.defaults().semanticOnly())) {
      store.reviewQueue(reviewQueue);
      for (var claim :
          List.of(
              new String[] {"incumbent", "Jordan works at Acme.", "authoritative"},
              new String[] {"challenger", "Jordan works at Globex.", "untrusted"})) {
        store.admit(
            MemoryRecord.create(
                claim[0],
                SCOPE,
                MemoryType.SEMANTIC,
                claim[1],
                Map.of(
                    "subject",
                    "jordan",
                    "predicate",
                    "employer",
                    "trust",
                    claim[2],
                    "authority",
                    "AGENT"),
                T0),
            claim[0].equals("incumbent") ? new float[] {0, 1, 0} : new float[] {1, 0, 0},
            AdmissionSettings.defaults(),
            MemoryGovernor.none(),
            T0,
            com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                "test: writes the engine directly"));
      }
      store
          .reviewItems(SCOPE, com.integrallis.memory.api.review.ReviewItem.Status.OPEN)
          .forEach(item -> queued.add(item.candidateId()));
      return store.recall(SCOPE, new float[] {1, 0, 0}, 5, MemoryFilter.any(), NOW).stream()
          .map(MemoryRecord::id)
          .toList();
    }
  }

  @Test
  void switchingTheReviewQueueOnHoldsAnUnresolvedConflictOutOfRecall() {
    var queuedOff = new java.util.ArrayList<String>();
    var queuedOn = new java.util.ArrayList<String>();

    var off = recallAfterAConflict(false, queuedOff);
    var on = recallAfterAConflict(true, queuedOn);

    assertThat(queuedOff).as("off: nothing is queued").isEmpty();
    assertThat(off).as("off: the standing challenger is recalled").contains("challenger");
    assertThat(queuedOn).as("on: the challenger awaits review").containsExactly("challenger");
    assertThat(on).as("on: and is held out of recall").doesNotContain("challenger");
  }

  /** Recall after forgetting the only source of a summary, under one derived-source policy. */
  private List<String> recallAfterForgettingASummarisedSource(
      com.integrallis.memory.api.model.DerivedSourcePolicy policy) {
    try (var store = storeWith(RetrievalSettings.defaults().semanticOnly())) {
      store.derivedSourcePolicy(policy);
      store.remember(
          MemoryRecord.create(
              "source", SCOPE, MemoryType.EPISODIC.id(), "Badge 4417.", Map.of(), T0),
          new float[] {1, 0, 0});
      store.remember(
          MemoryRecord.create(
              "summary",
              SCOPE,
              MemoryType.EPISODIC.id(),
              "Summary: badge 4417.",
              Map.of(com.integrallis.memory.api.model.Derivation.DERIVED_FROM_KEY, "source"),
              T0),
          new float[] {1, 0, 0});
      store.retireSelected(
          SCOPE,
          "source",
          com.integrallis.memory.api.temporal.InvalidationClaim.of(
              NOW, com.integrallis.memory.api.temporal.InvalidationReason.FORGOTTEN, "jordan", NOW),
          "forgotten",
          com.integrallis.memory.api.provenance.WriteAuthority.HUMAN);
      return store.recall(SCOPE, new float[] {1, 0, 0}, 5, MemoryFilter.any(), NOW).stream()
          .map(MemoryRecord::id)
          .toList();
    }
  }

  @Test
  void theDerivedSourcePolicyChangesWhetherASummaryOfAForgottenSourceIsRecalled() {
    var off =
        recallAfterForgettingASummarisedSource(
            com.integrallis.memory.api.model.DerivedSourcePolicy.OFF);
    var flag =
        recallAfterForgettingASummarisedSource(
            com.integrallis.memory.api.model.DerivedSourcePolicy.FLAG);
    var retire =
        recallAfterForgettingASummarisedSource(
            com.integrallis.memory.api.model.DerivedSourcePolicy.RETIRE_EXCLUSIVE);

    assertThat(off).as("off: the summary still answers").contains("summary");
    assertThat(flag).as("flag: still answers, marked for review").contains("summary");
    assertThat(retire)
        .as("retire-exclusive: retired with its only source")
        .doesNotContain("summary", "source");
  }

  /**
   * The packing strategy (#73) is observable: at the same budget, over the same ranked memories,
   * greedy fill injects whole memories and stops at the first that does not fit, while the index
   * lists every memory by id and first line, bodies left to be opened by id. Both stay within the
   * budget. Which strategy answers better is unmeasured.
   */
  @Test
  void packingStrategyIsObservable() {
    var ranked =
        List.of(
            MemoryRecord.create(
                "checklist",
                SCOPE,
                MemoryType.SEMANTIC,
                "Release checklist for the payments service\nStep one: freeze the branch. Step"
                    + " two: run the migration dry run. Step three: page the on-call engineer"
                    + " before the deploy window opens.",
                Map.of(),
                T0),
            MemoryRecord.create(
                "travel",
                SCOPE,
                MemoryType.SEMANTIC,
                "Jordan's travel preferences\nAisle seat, no red-eye flights, trains under four"
                    + " hours, and refundable fares when the trip is for work.",
                Map.of(),
                T0),
            MemoryRecord.create(
                "wifi",
                SCOPE,
                MemoryType.SEMANTIC,
                "Office wifi password rotation\nThe guest network password rotates on the first"
                    + " Monday of each month and is posted on the kitchen whiteboard.",
                Map.of(),
                T0));
    // At 85 tokens (measured exactly, footer included) greedy fits the checklist alone (two
    // memories cost 91) and the index lists all three (84).
    var budget = 85;
    var greedy =
        com.integrallis.memory.core.packing.ContextAssembler.builder()
            .header("Recalled:")
            .budgetTokens(budget)
            .build()
            .assemble(ranked, "");
    var index =
        com.integrallis.memory.core.packing.ContextAssembler.builder()
            .header("Recalled:")
            .budgetTokens(budget)
            .strategy(com.integrallis.memory.api.packing.PackingStrategy.INDEX)
            .build()
            .assemble(ranked, "");

    assertThat(greedy.tokensUsed()).isLessThanOrEqualTo(budget);
    assertThat(index.tokensUsed()).isLessThanOrEqualTo(budget);
    assertThat(greedy.included().stream().map(MemoryRecord::id)).containsExactly("checklist");
    assertThat(greedy.text()).contains("Step one: freeze the branch.");
    assertThat(index.included().stream().map(MemoryRecord::id))
        .containsExactly("checklist", "travel", "wifi");
    assertThat(index.dropped()).isEmpty();
    assertThat(index.text())
        .contains("[checklist] (semantic) Release checklist for the payments service")
        .contains("[travel] (semantic) Jordan's travel preferences")
        .contains("[wifi] (semantic) Office wifi password rotation")
        .contains(com.integrallis.memory.core.packing.ContextAssembler.INDEX_GUIDE)
        .doesNotContain("Step one")
        .doesNotContain("Aisle seat");
    // The index entries are the records as stored, not their one-line projections.
    assertThat(index.included().getFirst().content()).contains("Step one");
    assertThat(index.text()).isNotEqualTo(greedy.text());
  }

  /**
   * Two memories, the one nearer the query neither dated in March nor naming Marco; the other is
   * both. With one switch on, its ranking overtakes the nearer memory; with both off, it does not.
   */
  private List<String> recallTheMarchDinner(RetrievalSettings settings) {
    try (var store =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(3),
            new Bm25TextIndex(),
            settings.semanticOnly().withoutRecency())) {
      store.remember(
          MemoryRecord.create("near", SCOPE, MemoryType.EPISODIC, "a dinner", Map.of(), NOW)
              .withValidity(
                  com.integrallis.memory.api.temporal.TemporalValidity.startingAt(
                      T0.minus(Duration.ofDays(40)), NOW)),
          new float[] {1, 0, 0});
      store.remember(
          MemoryRecord.create(
                  "march", SCOPE, MemoryType.EPISODIC, "a dinner", Map.of("entities", "Marco"), NOW)
              .withValidity(
                  com.integrallis.memory.api.temporal.TemporalValidity.startingAt(
                      T0.plus(Duration.ofDays(10)), NOW)),
          new float[] {0.8f, 0.6f, 0});
      return store
          .recall(
              SCOPE,
              "What did Marco and I eat in March 2026?",
              new float[] {1, 0, 0},
              2,
              MemoryFilter.any(),
              NOW,
              false)
          .stream()
          .map(MemoryRecord::id)
          .toList();
    }
  }

  @Test
  void theTemporalWindowSwitchChangesWhatLeads() {
    assertThat(recallTheMarchDinner(RetrievalSettings.defaults())).containsExactly("near", "march");
    assertThat(recallTheMarchDinner(RetrievalSettings.defaults().withTemporalWindow(true)))
        .containsExactly("march", "near");
  }

  @Test
  void theEntityBoostSwitchChangesWhatLeads() {
    assertThat(recallTheMarchDinner(RetrievalSettings.defaults().withEntityBoost(true)))
        .containsExactly("march", "near");
  }

  /**
   * #282 (C14): the consolidation tier's section order is a switch whose every setting is
   * observable: over the same out-of-order sources, arrival, event-time and session order each cut
   * different sections.
   */
  @Test
  void everyConsolidationOrderCutsDifferentSectionsFromTheSameSources() {
    var day1 = T0;
    var day3 = T0.plus(Duration.ofDays(2));
    String[][] arrivals = {
      {"a1", "3", "S3"}, {"b1", "1", "S1"}, {"c1", "1", "S2"}, {"b2", "1", "S1"}
    };
    var cut = new java.util.LinkedHashMap<Object, List<String>>();
    for (var order : com.integrallis.memory.core.consolidation.Consolidation.Order.values()) {
      try (var store =
          new MemoryStore(
              new InMemoryDocumentStore(),
              new BruteForceVectorIndex(3),
              new Bm25TextIndex(),
              RetrievalSettings.defaults())) {
        var tier =
            com.integrallis.memory.core.consolidation.Consolidation.over(
                store,
                (texts, instruction) -> String.join(" | ", texts),
                new com.integrallis.memory.api.inference.Embedder() {
                  @Override
                  public float[] embed(String text) {
                    return new float[] {1, 0, 0};
                  }

                  @Override
                  public int dimension() {
                    return 3;
                  }
                },
                SCOPE,
                2,
                2,
                "consolidation");
        tier.order(order);
        for (var a : arrivals) {
          var at = a[1].equals("1") ? day1 : day3;
          store.remember(
              MemoryRecord.create(
                  a[0], SCOPE, MemoryType.EPISODIC, "turn " + a[0], Map.of("sessionId", a[2]), at),
              new float[] {1, 0, 0});
          tier.onSourceStored(a[0], NOW);
        }
        tier.flush(NOW);
        cut.put(
            order,
            store.records(SCOPE).stream()
                .filter(
                    r ->
                        r.typeId()
                            .equals(
                                com.integrallis.memory.core.consolidation.Consolidation
                                    .SECTION_TYPE))
                .map(
                    r ->
                        r.metadata()
                            .get(
                                com.integrallis.memory.core.consolidation.Consolidation
                                    .DERIVED_FROM_KEY))
                .sorted()
                .toList());
      }
    }
    assertThat(new java.util.HashSet<>(cut.values())).hasSize(cut.size());
  }
}
