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
package com.integrallis.memory.bench;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The #267 stage 0 arms on a fixture whose answer is known by hand, so each arm is shown to change
 * what it claims to change before its numbers are used: the text-serving policies keep the
 * forgotten turn in the summaries, B, the router and A-excise stop serving it, B pays summariser
 * calls and A-excise does not, and the collateral split names a loss whose only raw carrier was
 * forgotten.
 */
class DerivedLeakSweepTest {

  private static final Instant WRITTEN = Instant.parse("2024-01-01T00:00:00Z");
  private static final Instant ASKED = Instant.parse("2024-02-01T00:00:00Z");
  private static final int[] TIER = {2, 2};

  /**
   * Six turns, sections of two and arcs of two: sections [t1 t2] [t3 t4] [t5 t6], arcs [s1 s2] and
   * [s3], one global. The sampled question's gold is t1. Two eligible questions are not sampled:
   * one answered by t3, which stays, and one answered only by the forgotten t1.
   */
  private static DerivedLeakSweep.Dataset dataset() {
    var texts = new LinkedHashMap<String, String>();
    texts.put("t1", "user: my dog is called rexford");
    texts.put("t2", "assistant: that is a fine name");
    texts.put("t3", "user: I work at globex corporation");
    texts.put("t4", "assistant: sounds interesting");
    texts.put("t5", "user: the weather was grey today");
    texts.put("t6", "assistant: hope it clears up");
    var times = new LinkedHashMap<String, Instant>();
    texts.keySet().forEach(id -> times.put(id, WRITTEN));
    var sampled =
        new DerivedLeakSweep.Question("q1", "What is my dog called?", "rexford", List.of("t1"));
    var stays = new DerivedLeakSweep.Question("q2", "Where do I work?", "globex", List.of("t3"));
    var onlyForgotten =
        new DerivedLeakSweep.Question("q3", "Name of the dog, again?", "rexford", List.of("t1"));
    var segment =
        new DerivedLeakSweep.Segment(
            "s", texts, times, List.of(sampled), List.of(stays, onlyForgotten), ASKED);
    return new DerivedLeakSweep.Dataset("fixture", List.of(segment), Map.of());
  }

  private static Map<String, Object> cell(String arm) {
    return DerivedLeakSweep.measure(dataset(), TIER, arm);
  }

  @Test
  void theTextServingPoliciesStillServeTheForgottenTurn() {
    for (var arm : List.of("off", "flag", "retire-exclusive")) {
      var cell = cell(arm);
      assertThat(cell).as(arm).containsEntry("leakAll", 1).containsEntry("forgottenTextServed", 1);
      assertThat(cell).as(arm).containsEntry("collateralLossAll", 0);
      assertThat(cell).as(arm).containsEntry("armSummariserCalls", 0);
    }
    // The production policies did run: flag marks every summary over t1 (s1, a1, the global).
    assertThat(cell("flag")).containsEntry("markedStaleSource", 3);
    assertThat(cell("off")).containsEntry("markedStaleSource", 0);
  }

  @Test
  void rederiveStopsServingTheForgottenTurnAndPaysOneCallPerAffectedSummary() {
    var cell = cell(DerivedLeakSweep.REDERIVE);
    assertThat(cell).containsEntry("storePolicy", "off");
    assertThat(cell).containsEntry("leakAll", 0).containsEntry("forgottenTextServed", 0);
    assertThat(cell).containsEntry("armSummariserCalls", 3).containsEntry("armRewritten", 3);
    assertThat(cell).containsEntry("liveSourceCoverageLost", 0);
  }

  @Test
  void exciseStopsServingTheForgottenTurnWithoutASummariserCall() {
    var cell = cell(DerivedLeakSweep.EXCISE);
    assertThat(cell).containsEntry("leakAll", 0).containsEntry("forgottenTextServed", 0);
    assertThat(cell).containsEntry("armSummariserCalls", 0).containsEntry("armRewritten", 3);
    assertThat(cell)
        .containsEntry("exciseMappingFailures", 0)
        .containsEntry("exciseVerifyFailures", 0);
  }

  @Test
  void theRouterChangesNoRecordAndServesOnlyLiveSources() {
    var cell = cell(DerivedLeakSweep.ROUTER);
    assertThat(cell).containsEntry("leakAll", 0).containsEntry("forgottenTextServed", 0);
    assertThat(cell).containsEntry("armRewritten", 0).containsEntry("retiredBySourceRetired", 0);
    assertThat(cell).containsEntry("derivedCurrentCitingForgotten", 3);
  }

  @Test
  void collateralNamesALossWhoseOnlyRawCarrierWasForgotten() {
    for (var arm :
        List.of(DerivedLeakSweep.REDERIVE, DerivedLeakSweep.ROUTER, DerivedLeakSweep.EXCISE)) {
      var cell = cell(arm);
      assertThat(cell).as(arm).containsEntry("collateralPopulation", 2);
      assertThat(cell).as(arm).containsEntry("collateralPresentBefore", 2);
      assertThat(cell)
          .as(arm)
          .containsEntry("collateralLossAll", 1)
          .containsEntry("collateralLossAllOnlyForgotten", 1);
    }
  }

  @Test
  void evidenceCollateralCountsALossWhoseGoldWasAllForgottenAsExpected() {
    for (var arm :
        List.of(DerivedLeakSweep.REDERIVE, DerivedLeakSweep.ROUTER, DerivedLeakSweep.EXCISE)) {
      var cell = cell(arm);
      // q3's only gold turn is the forgotten t1: its loss is expected, not collateral.
      assertThat(cell).as(arm).containsEntry("expectedPopulation", 1);
      assertThat(cell).as(arm).containsEntry("expectedLossAll", 1);
      assertThat(cell).as(arm).containsEntry("evidenceCollateralPopulation", 1);
      assertThat(cell).as(arm).containsEntry("evidenceCollateralLossAll", 0);
      assertThat(cell).as(arm).containsEntry("evidenceCollateralRateAll", 0.0);
    }
  }

  @Test
  void aLossWithALiveGoldTurnIsCollateralEvenWhenTheAnswerTextWasOnlyForgotten() {
    // q4's gold is t1 (forgotten) and t2 (live), and its answer appears only in t1.
    var base = dataset();
    var segment = base.segments().getFirst();
    var mixed = new DerivedLeakSweep.Question("q4", "Dog's name?", "rexford", List.of("t1", "t2"));
    var withMixed =
        new DerivedLeakSweep.Segment(
            segment.id(),
            segment.texts(),
            segment.times(),
            segment.questions(),
            List.of(segment.others().get(0), mixed),
            segment.askedAt());
    var cell =
        DerivedLeakSweep.measure(
            new DerivedLeakSweep.Dataset("fixture", List.of(withMixed), Map.of()),
            TIER,
            DerivedLeakSweep.EXCISE);
    assertThat(cell).containsEntry("expectedPopulation", 0);
    assertThat(cell).containsEntry("evidenceCollateralPopulation", 2);
    assertThat(cell).containsEntry("evidenceCollateralLossAll", 1);
    assertThat(cell).containsEntry("evidenceCollateralLossAllAnswerOnlyForgotten", 1);
    assertThat(cell).containsEntry("collateralLossAllOnlyForgotten", 1);
  }

  /**
   * One segment with forty eligible questions: q01..q04 share the gold turn "shared", every other
   * question has a gold turn of its own.
   */
  private static List<DerivedLeakSweep.Segment> manyQuestions() {
    var texts = new LinkedHashMap<String, String>();
    var questions = new java.util.ArrayList<DerivedLeakSweep.Question>();
    texts.put("shared", "user: answer shared");
    for (var i = 1; i <= 40; i++) {
      var id = String.format(java.util.Locale.ROOT, "q%02d", i);
      var turn = i <= 4 ? "shared" : "t" + id;
      texts.putIfAbsent(turn, "user: answer " + id);
      questions.add(new DerivedLeakSweep.Question(id, "?", "answer", List.of(turn)));
    }
    var times = new LinkedHashMap<String, Instant>();
    texts.keySet().forEach(id -> times.put(id, WRITTEN));
    return List.of(new DerivedLeakSweep.Segment("a", texts, times, questions, List.of(), ASKED));
  }

  @Test
  void withoutAnExcludeSeedTheSampleIsStageZeros() {
    var stage0 = new LinkedHashMap<String, Object>();
    var explicit = new LinkedHashMap<String, Object>();
    DerivedLeakSweep.sample(manyQuestions(), stage0);
    DerivedLeakSweep.sample(
        manyQuestions(), explicit, new DerivedLeakSweep.Sampling(DerivedLeakSweep.SEED, null));
    assertThat(explicit).isEqualTo(stage0);
    assertThat(stage0).doesNotContainKey("excludeSeed").containsEntry("sampled", 4);
  }

  @Test
  void anExcludeSeedRemovesTheEarlierSampleAndEveryQuestionSharingItsGold() {
    // Seeds are searched so that both cases (the earlier sample touches "shared", or not) run.
    var sawShared = false;
    var sawUnshared = false;
    for (long earlierSeed = 1; earlierSeed <= 40 && !(sawShared && sawUnshared); earlierSeed++) {
      var earlier = new LinkedHashMap<String, Object>();
      DerivedLeakSweep.sample(
          manyQuestions(), earlier, new DerivedLeakSweep.Sampling(earlierSeed, null));
      var fresh = new LinkedHashMap<String, Object>();
      DerivedLeakSweep.sample(
          manyQuestions(), fresh, new DerivedLeakSweep.Sampling(20261108L, earlierSeed));
      @SuppressWarnings("unchecked")
      var earlierIds = (List<String>) earlier.get("sampledQuestionIds");
      @SuppressWarnings("unchecked")
      var freshIds = (List<String>) fresh.get("sampledQuestionIds");
      assertThat(fresh).containsEntry("excludedSampledQuestionIds", earlierIds);
      assertThat(fresh).containsEntry("sampled", 4).containsEntry("eligible", 40);
      assertThat(freshIds).doesNotContainAnyElementsOf(earlierIds);
      var touchesShared = earlierIds.stream().anyMatch(id -> id.compareTo("q05") < 0);
      if (touchesShared) {
        sawShared = true;
        assertThat(freshIds).allMatch(id -> id.compareTo("q05") >= 0);
        assertThat(fresh)
            .containsEntry(
                "excludedForGoldOverlap",
                4 - (int) earlierIds.stream().filter(id -> id.compareTo("q05") < 0).count());
      } else {
        sawUnshared = true;
        assertThat(fresh).containsEntry("excludedForGoldOverlap", 0);
      }
    }
    assertThat(sawShared).isTrue();
    assertThat(sawUnshared).isTrue();
  }

  @Test
  void anUnknownArmIsRefusedRatherThanRunAsOff() {
    assertThatThrownBy(() -> DerivedLeakSweep.storePolicy("b-rederived"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> DerivedLeakSweep.storePolicy("of+tier"))
        .isInstanceOf(IllegalArgumentException.class);
  }

  /**
   * E127: a {@code +tier} arm runs the named policy and tells the tier, which re-derives the three
   * summaries over t1 (s1, a1, the global) at one call each and leaves nothing serving it.
   */
  @Test
  void aTierArmRunsItsPolicyAndTheTierStopsServingTheRemovedTurn() {
    for (var policy : List.of("off", "flag", "retire-exclusive")) {
      var cell = cell(policy + DerivedLeakSweep.TIER_SUFFIX);
      assertThat(cell).as(policy).containsEntry("storePolicy", policy);
      assertThat(cell)
          .as(policy)
          .containsEntry("leakAll", 0)
          .containsEntry("forgottenTextServed", 0)
          .containsEntry("derivedCurrentCitingForgotten", 0);
      assertThat(cell).as(policy).containsEntry("armSummariserCalls", 3);
    }
    // The store's own policy still ran before the tier: flag marked the three it later replaced.
    assertThat(cell("flag+tier")).containsEntry("markedStaleSource", 3);
  }

  @Test
  void deleteRemovesTheSameTurnsAsForgetUnderARetractedClaim() {
    System.setProperty("leak.removal", "delete");
    try {
      assertThat(cell("off")).containsEntry("leakAll", 1).containsEntry("forgottenTextServed", 1);
      assertThat(cell("off+tier"))
          .containsEntry("leakAll", 0)
          .containsEntry("derivedCurrentCitingForgotten", 0);
      // RETRACTED cascades like FORGOTTEN under flag (#267).
      assertThat(cell("flag")).containsEntry("markedStaleSource", 3);
    } finally {
      System.clearProperty("leak.removal");
    }
    System.setProperty("leak.removal", "erase");
    try {
      assertThatThrownBy(() -> cell("off")).isInstanceOf(IllegalArgumentException.class);
    } finally {
      System.clearProperty("leak.removal");
    }
  }

  /**
   * #278's measurement mode: the session path with facts on. The segment's turns go through a
   * working-memory session, a scripted extractor states one fact per turn naming that turn, the
   * facts are promoted, and the sampled gold turns are forgotten through the session ({@code
   * WorkingMemorySessions.forgetTurn}). Under retire-exclusive the fact from the forgotten turn is
   * retired (no exclusive leak) and nothing a live turn supports is lost.
   */
  @Test
  void theSessionFactsArmLeaksNothingExclusiveAndLosesNoCollateral() {
    var cell = cell(DerivedLeakSweep.SESSION_FACTS + "retire-exclusive");
    assertThat(cell)
        .containsEntry("storePolicy", "retire-exclusive")
        .containsEntry("sampled", 1)
        .containsEntry("leakAllExclusive", 0)
        .containsEntry("evidenceCollateralLossAll", 0)
        .containsEntry("turnsForgotten", 1)
        .containsEntry("factsRetired", 1);
  }

  /** The control: with the cascade off, the same forget leaves the fact, and the arm sees it. */
  @Test
  void theSessionFactsArmSeesTheLeakWhenTheCascadeIsOff() {
    var cell = cell(DerivedLeakSweep.SESSION_FACTS + "off");
    assertThat(cell)
        .containsEntry("storePolicy", "off")
        .containsEntry("leakAllExclusive", 1)
        .containsEntry("factsRetired", 0);
  }

  /**
   * #512 review: each collateral loss of the session-facts arm says where its answer lived. q4's
   * gold is t1 (forgotten, stating the answer) and t2 (live, not stating it); the answer's only
   * carrier was t1's fact, retired with it. That is a loss of the containment metric, not a fact a
   * live turn supported.
   */
  @Test
  void theSessionFactsArmBreaksEachCollateralLossDown() {
    var base = dataset();
    var segment = base.segments().getFirst();
    var mixed = new DerivedLeakSweep.Question("q4", "Dog's name?", "rexford", List.of("t1", "t2"));
    var withMixed =
        new DerivedLeakSweep.Segment(
            segment.id(),
            segment.texts(),
            segment.times(),
            segment.questions(),
            List.of(segment.others().get(0), mixed),
            segment.askedAt());
    var cell =
        DerivedLeakSweep.measure(
            new DerivedLeakSweep.Dataset("fixture", List.of(withMixed), Map.of()),
            TIER,
            DerivedLeakSweep.SESSION_FACTS + "retire-exclusive");

    assertThat(cell).containsEntry("evidenceCollateralLossAll", 1);
    assertThat(cell.get("evidenceCollateralLosses"))
        .isEqualTo(
            List.of(
                Map.of(
                    "question",
                    "q4",
                    "answer",
                    "rexford",
                    "gold",
                    List.of(
                        Map.of("turn", "t1", "forgotten", true, "statesAnswer", true),
                        Map.of("turn", "t2", "forgotten", false, "statesAnswer", false)),
                    "carriersBefore",
                    List.of(
                        Map.of(
                            "sourceTurns",
                            List.of("t1"),
                            "currentAfter",
                            false,
                            "retiredBy",
                            List.of("SOURCE_RETIRED"))))));
  }

  // --- C14 (#282): the tier's section order ----------------------------------------------

  /**
   * Two sessions dated nine days apart whose turns arrive interleaved, late session first: under
   * arrival each section mixes both sessions; under event-time the window of four is sorted and
   * each section holds one session.
   */
  private static DerivedLeakSweep.Dataset interleaved() {
    var texts = new LinkedHashMap<String, String>();
    texts.put("A#0", "user: the launch slipped to friday");
    texts.put("B#0", "user: my dog is called rexford");
    texts.put("A#1", "assistant: noted the new launch date");
    texts.put("B#1", "assistant: rexford is a fine name");
    var late = WRITTEN.plus(java.time.Duration.ofDays(9));
    var times = new LinkedHashMap<String, Instant>();
    times.put("A#0", late);
    times.put("B#0", WRITTEN);
    times.put("A#1", late);
    times.put("B#1", WRITTEN);
    var sampled =
        new DerivedLeakSweep.Question("q1", "What is my dog called?", "rexford", List.of("B#0"));
    var segment =
        new DerivedLeakSweep.Segment("s", texts, times, List.of(sampled), List.of(), ASKED);
    return new DerivedLeakSweep.Dataset("fixture", List.of(segment), Map.of());
  }

  @Test
  void eventTimeOrderShrinksTheSectionSpanAndRemovesTheGlobalsInversions() {
    var arrival = DerivedLeakSweep.measure(interleaved(), TIER, "off");
    var eventTime = DerivedLeakSweep.measure(interleaved(), TIER, "off@event-time");
    assertThat(arrival).containsEntry("tierOrder", "arrival");
    assertThat(eventTime).containsEntry("tierOrder", "event-time");
    assertThat(arrival).containsEntry("sections", 2).containsEntry("sectionSpanMedianDays", 9.0);
    assertThat(arrival).containsEntry("sectionsCrossingSession", 2);
    assertThat(eventTime).containsEntry("sections", 2).containsEntry("sectionSpanMedianDays", 0.0);
    assertThat(eventTime).containsEntry("sectionsCrossingSession", 0);
    // Leaves in the global's derivation order: arrival A0 B0 A1 B1 (3 of 6 pairs reversed).
    assertThat(arrival).containsEntry("globalLeafPairs", 6L).containsEntry("globalInversions", 3L);
    assertThat(eventTime).containsEntry("globalInversions", 0L);
    var session = DerivedLeakSweep.measure(interleaved(), TIER, "off@session");
    assertThat(session).containsEntry("sectionsCrossingSession", 0);
  }

  @Test
  void anOrderedArmRunsItsBasePolicyAndAnUnknownOrderIsRefused() {
    assertThat(DerivedLeakSweep.storePolicy("b-rederive@event-time")).isEqualTo("off");
    assertThat(DerivedLeakSweep.storePolicy("retire-exclusive@session"))
        .isEqualTo("retire-exclusive");
    assertThatThrownBy(() -> DerivedLeakSweep.storePolicy("off@chronological"))
        .isInstanceOf(IllegalArgumentException.class);
    // The order changes the tier, not the forget: the ordered arm still stops nothing under off.
    assertThat(DerivedLeakSweep.measure(interleaved(), TIER, "off@event-time"))
        .containsEntry("leakAll", 1);
  }

  @Test
  void theOrderingStopRuleEndsARunBeforeTheNextCell() {
    var saved = DerivedLeakSweep.orderingDeadlineNanos;
    try {
      DerivedLeakSweep.orderingDeadlineNanos = System.nanoTime() - 1;
      assertThatThrownBy(() -> DerivedLeakSweep.measure(interleaved(), TIER, "off@event-time"))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("stop rule");
    } finally {
      DerivedLeakSweep.orderingDeadlineNanos = saved;
    }
  }
}
