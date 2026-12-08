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

import com.integrallis.memory.api.inference.Summarizer;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The survival harness's own contract (#265): the verbatim arm keeps every answer, a summariser
 * that drops one loses exactly that one, the fan-in arm writes the expected number of summaries,
 * and the working-memory arm compacts and scores the rolling summary.
 */
class SummarySurvivalSweepTest {

  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");

  private static SummarySurvivalSweep.Case caseOf(String id, int turns, String... answers) {
    var list = new java.util.ArrayList<SummarySurvivalSweep.Turn>();
    for (var i = 0; i < turns; i++) {
      var text = "user: turn " + i + " of " + id + (i == 1 ? " the answer is " + answers[0] : "");
      list.add(new SummarySurvivalSweep.Turn(id + "#" + i, text, T0.plus(Duration.ofMinutes(i))));
    }
    return new SummarySurvivalSweep.Case(
        id, "g", list, List.of(answers), T0.plus(Duration.ofDays(1)));
  }

  @Test
  void theVerbatimArmKeepsEveryAnswer() {
    var cases = List.of(caseOf("q1", 5, "Lisbon"), caseOf("q2", 3, "Business Administration"));
    var cell =
        SummarySurvivalSweep.measure("t", "extractive", cases, SummarySurvivalSweep.VERBATIM, 1500);
    assertThat(cell.answers()).isEqualTo(2);
    assertThat(cell.measurable()).isEqualTo(2);
    assertThat(cell.survived()).isEqualTo(2);
    assertThat(cell.survival()).isEqualTo(1.0);
    assertThat(cell.casesAllSurvived()).isEqualTo(2);
    assertThat(cell.summaries()).isEqualTo(2);
  }

  @Test
  void aSummariserThatDropsTheAnswerLosesExactlyIt() {
    Summarizer forgetful = (texts, instruction) -> "a summary that keeps nothing specific";
    var cases = List.of(caseOf("q1", 5, "Lisbon"), caseOf("q2", 3, "Acme"));
    var cell = SummarySurvivalSweep.measure("t", "consolidate", cases, forgetful, 1500);
    assertThat(cell.survived()).isZero();
    assertThat(cell.casesAllSurvived()).isZero();
    assertThat(cell.calls()).isEqualTo(2);
    assertThat(cell.charsIn()).isPositive();
    assertThat(cell.byGroup().get("g")).containsExactly(2, 0);
  }

  @Test
  void containmentIsCaseAndWhitespaceInsensitiveButNotFuzzy() {
    var c = caseOf("q", 2, "Business Administration");
    assertThat(SummarySurvivalSweep.survived(c, "She studied  business\nADMINISTRATION."))
        .isEqualTo(1);
    assertThat(SummarySurvivalSweep.survived(c, "She studied business admin.")).isZero();
  }

  @Test
  void theFanInArmWritesOneSummaryPerChunk() {
    var cases = List.of(caseOf("q1", 7, "Lisbon"));
    var cell =
        SummarySurvivalSweep.measure("t", "fanin:3", cases, SummarySurvivalSweep.VERBATIM, 1500);
    assertThat(cell.summaries()).isEqualTo(3); // 3 + 3 + 1
    assertThat(cell.calls()).isEqualTo(3);
    assertThat(cell.survived()).isEqualTo(1);
  }

  @Test
  void theWorkingMemoryArmCompactsUnderASmallBudgetAndScoresTheRollingSummary() {
    var kept = new java.util.concurrent.atomic.AtomicInteger();
    Summarizer rolling =
        (texts, instruction) -> {
          kept.incrementAndGet();
          // Keeps the first answer-bearing line it sees, drops the rest: a partial summariser.
          return texts.stream()
              .filter(t -> t.contains("Lisbon"))
              .findFirst()
              .orElse("nothing kept");
        };
    var cases = List.of(caseOf("q1", 40, "Lisbon"));
    var cell = SummarySurvivalSweep.measure("t", "wm", cases, rolling, 60);
    assertThat(cell.summaries()).isPositive();
    assertThat(kept.get()).isEqualTo(cell.summaries());
    // The answer turn was among the first folded; whether it survives depends on the summariser
    // keeping it across every later fold, which this one does by re-emitting its own summary.
    assertThat(cell.answers()).isEqualTo(1);
  }

  @Test
  void anAnswerAbsentFromItsOwnHaystackIsUnmeasurableNotLost() {
    // The dataset's answer string is a reformulation the turns never contain verbatim.
    var turns =
        List.of(
            new SummarySurvivalSweep.Turn("q#0", "user: I am twenty-eight.", T0),
            new SummarySurvivalSweep.Turn("q#1", "assistant: noted", T0.plusSeconds(1)));
    var c =
        new SummarySurvivalSweep.Case("q", "g", turns, List.of("28 years old"), T0.plusSeconds(60));
    var cell =
        SummarySurvivalSweep.measure(
            "t", "extractive", List.of(c), SummarySurvivalSweep.VERBATIM, 1500);
    assertThat(cell.answers()).isEqualTo(1);
    assertThat(cell.measurable()).isZero();
    assertThat(cell.unmeasurable()).isEqualTo(1);
    assertThat(cell.survived()).isZero();
    assertThat(cell.survival()).isNaN();
    assertThat(cell.casesAllSurvived()).isZero();
  }

  private static SummarySurvivalSweep.Case grouped(String id, String group) {
    return new SummarySurvivalSweep.Case(
        id, group, List.of(), List.of("answer " + id), T0.plusSeconds(60));
  }

  @Test
  void explicitCaseIdsSelectInTheOrderGivenAndRefuseUnknownIds() {
    var cases = List.of(grouped("a", "x"), grouped("b", "x"), grouped("c", "y"));
    var selected = SummarySurvivalSweep.select(cases, "c, a", null);
    assertThat(selected.stream().map(SummarySurvivalSweep.Case::id)).containsExactly("c", "a");
    assertThatThrownBy(() -> SummarySurvivalSweep.select(cases, "a,zz", null))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("zz");
    assertThatThrownBy(() -> SummarySurvivalSweep.select(cases, "a", "2:1"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(SummarySurvivalSweep.select(cases, null, null)).isEqualTo(cases);
  }

  @Test
  void aStratifiedSampleIsDeterministicProportionalAndCoversEveryGroup() {
    var cases = new java.util.ArrayList<SummarySurvivalSweep.Case>();
    for (int i = 0; i < 120; i++) {
      cases.add(grouped("multi-" + i, "multi-session"));
    }
    for (int i = 0; i < 60; i++) {
      cases.add(grouped("single-" + i, "single-session-user"));
    }
    for (int i = 0; i < 20; i++) {
      cases.add(grouped("pref-" + i, "single-session-preference"));
    }
    var first = SummarySurvivalSweep.select(cases, null, "20:265");
    var again = SummarySurvivalSweep.select(cases, null, "20:265");
    assertThat(first).hasSize(20);
    assertThat(first.stream().map(SummarySurvivalSweep.Case::id))
        .containsExactlyElementsOf(again.stream().map(SummarySurvivalSweep.Case::id).toList());
    assertThat(first.stream().map(SummarySurvivalSweep.Case::id).distinct()).hasSize(20);
    var byGroup = new java.util.TreeMap<String, Integer>();
    first.forEach(c -> byGroup.merge(c.group(), 1, Integer::sum));
    // 120:60:20 of 200 at n = 20 is 12:6:2.
    assertThat(byGroup)
        .containsEntry("multi-session", 12)
        .containsEntry("single-session-user", 6)
        .containsEntry("single-session-preference", 2);
    var other = SummarySurvivalSweep.select(cases, null, "20:266");
    assertThat(other.stream().map(SummarySurvivalSweep.Case::id).toList())
        .isNotEqualTo(first.stream().map(SummarySurvivalSweep.Case::id).toList());
    // A tiny group still gets one when n allows.
    var withTiny = new java.util.ArrayList<>(cases);
    withTiny.add(grouped("rare-0", "knowledge-update"));
    var floor = SummarySurvivalSweep.select(withTiny, null, "20:265");
    assertThat(floor.stream().map(SummarySurvivalSweep.Case::group)).contains("knowledge-update");
    assertThat(floor).hasSize(20);
    // Asking for everything or more returns everything.
    assertThat(SummarySurvivalSweep.select(cases, null, "500:1")).hasSize(200);
  }

  // --- C11 (#277): claims beside the episodes the pass folds --------------------------------

  private static SummarySurvivalSweep.Case claimCase(String id) {
    var turns = new java.util.ArrayList<SummarySurvivalSweep.Turn>();
    for (var i = 0; i < 4; i++) {
      turns.add(
          new SummarySurvivalSweep.Turn(
              id + "#" + i, "user: episode " + i + " of " + id, T0.plus(Duration.ofMinutes(i))));
    }
    var claims =
        List.of(
            new SummarySurvivalSweep.Claim(
                id + "-c0", "Jordan", "observation", "Jordan is allergic to peanuts.", T0),
            new SummarySurvivalSweep.Claim(
                id + "-c1", "Sam", "observation", "Sam moved to Lisbon in March.", T0));
    return new SummarySurvivalSweep.Case(
        id, "g", turns, List.of("Lisbon"), T0.plus(Duration.ofDays(1)), claims);
  }

  @Test
  void claimsStoredAsClaimsStayCurrentAndRetrievableAndNoSummaryCitesThem() {
    var cell = SummarySurvivalSweep.measureClaims("t", "claims", List.of(claimCase("q1")));
    assertThat(cell.claims()).isEqualTo(2);
    assertThat(cell.current()).isEqualTo(2);
    assertThat(cell.retrievableBefore()).isEqualTo(2);
    assertThat(cell.retrievableAfter()).isEqualTo(2);
    assertThat(cell.lostToPass()).isZero();
    assertThat(cell.summariesCitingClaims()).isZero();
    // The pass did run: the four episodes were folded into one summary.
    assertThat(cell.episodesFolded()).isEqualTo(4);
    assertThat(cell.summaries()).isEqualTo(1);
  }

  @Test
  void anEpisodeCarryingAClaimIsNotFolded() {
    var cell =
        SummarySurvivalSweep.measureClaims("t", "claims:spo-episodic", List.of(claimCase("q1")));
    assertThat(cell.current()).isEqualTo(2);
    assertThat(cell.lostToPass()).isZero();
    assertThat(cell.summariesCitingClaims()).isZero();
    assertThat(cell.episodesFolded()).isEqualTo(4);
  }

  @Test
  void theSensitivityArmFoldsBareEpisodicClaimsAndTheMetricSeesIt() {
    var cell =
        SummarySurvivalSweep.measureClaims("t", "claims:bare-episodic", List.of(claimCase("q1")));
    assertThat(cell.claims()).isEqualTo(2);
    assertThat(cell.current()).isZero();
    assertThat(cell.retrievableBefore()).isEqualTo(2);
    assertThat(cell.lostToPass()).isEqualTo(2);
    assertThat(cell.summariesCitingClaims()).isEqualTo(1);
    assertThat(cell.episodesFolded()).isEqualTo(6);
  }

  @Test
  void anUnknownClaimsArmIsRefused() {
    assertThatThrownBy(
            () -> SummarySurvivalSweep.measureClaims("t", "claims:other", List.of(claimCase("q"))))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void locomoObservationsAreLoadedAsClaimsFiledUnderTheirSpeaker(
      @org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws java.io.IOException {
    var file = dir.resolve("locomo.json");
    java.nio.file.Files.writeString(
        file,
        """
        [{"sample_id": "conv-1",
          "conversation": {"speaker_a": "Ann", "speaker_b": "Bo",
            "session_1": [{"speaker": "Ann", "dia_id": "D1:1", "text": "I paint."},
                          {"speaker": "Bo", "dia_id": "D1:2", "text": "I run."}],
            "session_2": [{"speaker": "Ann", "dia_id": "D2:1", "text": "Still painting."}]},
          "observation": {
            "session_1_observation": {"Ann": [["Ann paints.", "D1:1"]], "Bo": [["Bo runs.", "D1:2"]]},
            "session_2_observation": {"Ann": [["Ann still paints.", ["D2:1"]]]}},
          "qa": [{"question": "q", "answer": "paints", "category": 1}]}]
        """);
    var cases = SummarySurvivalSweep.locomo(file, Integer.MAX_VALUE);
    assertThat(cases).singleElement();
    var claims = cases.getFirst().claims();
    assertThat(claims)
        .extracting(SummarySurvivalSweep.Claim::subject, SummarySurvivalSweep.Claim::text)
        .containsExactly(
            org.assertj.core.groups.Tuple.tuple("Ann", "Ann paints."),
            org.assertj.core.groups.Tuple.tuple("Bo", "Bo runs."),
            org.assertj.core.groups.Tuple.tuple("Ann", "Ann still paints."));
    assertThat(claims).extracting(SummarySurvivalSweep.Claim::id).doesNotHaveDuplicates();
    // Each claim is dated within the case, before the question is asked.
    assertThat(claims).allSatisfy(c -> assertThat(c.at()).isBefore(cases.getFirst().askedAt()));
  }

  @Test
  void longMemEvalEvidenceTurnsAreLoadedAsClaims(
      @org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws java.io.IOException {
    var file = dir.resolve("lme.json");
    java.nio.file.Files.writeString(
        file,
        """
        [{"question_id": "q1", "question_type": "single-session-user", "question": "where?",
          "question_date": "2023/05/30 (Tue) 10:00", "answer": "Lisbon",
          "answer_session_ids": ["s1"], "haystack_dates": ["2023/05/20 (Sat) 09:00"],
          "haystack_session_ids": ["s1"],
          "haystack_sessions": [[{"role": "user", "content": "I moved to Lisbon.", "has_answer": true},
                                 {"role": "assistant", "content": "Nice city."}]]}]
        """);
    var cases = SummarySurvivalSweep.longMemEval(file, Integer.MAX_VALUE);
    assertThat(cases).singleElement();
    assertThat(cases.getFirst().claims())
        .singleElement()
        .satisfies(
            c -> {
              assertThat(c.subject()).isEqualTo("user");
              assertThat(c.text()).isEqualTo("user: I moved to Lisbon.");
              assertThat(c.id()).isNotEqualTo("s1#0");
            });
  }

  @Test
  void theStopRuleEndsARunBetweenCases() {
    var saved = SummarySurvivalSweep.deadlineNanos;
    try {
      SummarySurvivalSweep.deadlineNanos = System.nanoTime() - 1;
      assertThatThrownBy(
              () -> SummarySurvivalSweep.measureClaims("t", "claims", List.of(claimCase("q"))))
          .isInstanceOf(SummarySurvivalSweep.StopRuleReached.class);
      assertThatThrownBy(
              () ->
                  SummarySurvivalSweep.measure(
                      "t", "extractive", List.of(caseOf("q", 3, "x")), null, 1500))
          .isInstanceOf(SummarySurvivalSweep.StopRuleReached.class);
    } finally {
      SummarySurvivalSweep.deadlineNanos = saved;
    }
  }

  @Test
  void aClaimDatedAfterTheQuestionIsNotYetValidRatherThanInvalidated() {
    var turns =
        List.of(
            new SummarySurvivalSweep.Turn("t0", "user: episode zero", T0),
            new SummarySurvivalSweep.Turn("t1", "user: episode one", T0.plusSeconds(60)));
    var asked = T0.plus(Duration.ofDays(1));
    var late =
        new SummarySurvivalSweep.Claim(
            "late", "user", "evidence", "user: I moved to Porto.", asked.plus(Duration.ofDays(3)));
    var c = new SummarySurvivalSweep.Case("q", "g", turns, List.of("Porto"), asked, List.of(late));
    var cell = SummarySurvivalSweep.measureClaims("t", "claims", List.of(c));
    assertThat(cell.current()).isZero();
    assertThat(cell.notYetValid()).isEqualTo(1);
    assertThat(cell.invalidated()).isZero();
    var bare =
        SummarySurvivalSweep.measureClaims("t", "claims:bare-episodic", List.of(claimCase("q2")));
    assertThat(bare.invalidated()).isEqualTo(2);
    assertThat(bare.notYetValid()).isZero();
  }

  // --- C11 follow-up (#277): validity read after each case's latest event ---------------------

  private static SummarySurvivalSweep.Case lateEvidenceCase() {
    var turns =
        List.of(
            new SummarySurvivalSweep.Turn("t0", "user: episode zero", T0),
            new SummarySurvivalSweep.Turn("t1", "user: episode one", T0.plusSeconds(60)));
    var asked = T0.plus(Duration.ofDays(1));
    var early =
        new SummarySurvivalSweep.Claim("early", "user", "evidence", "user: I live in Lisbon.", T0);
    var late =
        new SummarySurvivalSweep.Claim(
            "late", "user", "evidence", "user: I moved to Porto.", asked.plus(Duration.ofDays(3)));
    return new SummarySurvivalSweep.Case(
        "q", "g", turns, List.of("Porto"), asked, List.of(early, late));
  }

  @Test
  void readAtLatestEventBringsAClaimDatedAfterTheQuestionIntoScope() {
    var question =
        SummarySurvivalSweep.measureClaims(
            "t", "claims", List.of(lateEvidenceCase()), SummarySurvivalSweep.ReadAt.QUESTION);
    assertThat(question.current()).isEqualTo(1);
    assertThat(question.notYetValid()).isEqualTo(1);
    assertThat(question.casesReadLater()).isZero();
    var latest =
        SummarySurvivalSweep.measureClaims(
            "t", "claims", List.of(lateEvidenceCase()), SummarySurvivalSweep.ReadAt.LATEST_EVENT);
    assertThat(latest.claims()).isEqualTo(2);
    assertThat(latest.current()).isEqualTo(2);
    assertThat(latest.notYetValid()).isZero();
    assertThat(latest.invalidated()).isZero();
    assertThat(latest.casesReadLater()).isEqualTo(1);
    // The "before" probe stays at the question time, when the late claim is not valid yet.
    assertThat(latest.retrievableBefore()).isEqualTo(1);
    assertThat(latest.retrievableAfter()).isEqualTo(2);
    assertThat(latest.lostToPass()).isZero();
  }

  @Test
  void readAtLatestEventLeavesACaseWithoutLaterEventsWhereItWas() {
    var question =
        SummarySurvivalSweep.measureClaims(
            "t",
            "claims:bare-episodic",
            List.of(claimCase("q1")),
            SummarySurvivalSweep.ReadAt.QUESTION);
    var latest =
        SummarySurvivalSweep.measureClaims(
            "t",
            "claims:bare-episodic",
            List.of(claimCase("q1")),
            SummarySurvivalSweep.ReadAt.LATEST_EVENT);
    assertThat(latest.casesReadLater()).isZero();
    assertThat(latest.current()).isEqualTo(question.current()).isZero();
    assertThat(latest.lostToPass()).isEqualTo(question.lostToPass()).isEqualTo(2);
  }

  @Test
  void theReadAtSwitchParsesItsTwoValuesAndRefusesAnyOther() {
    assertThat(SummarySurvivalSweep.ReadAt.parse(null))
        .isEqualTo(SummarySurvivalSweep.ReadAt.QUESTION);
    assertThat(SummarySurvivalSweep.ReadAt.parse("question"))
        .isEqualTo(SummarySurvivalSweep.ReadAt.QUESTION);
    assertThat(SummarySurvivalSweep.ReadAt.parse("latest-event"))
        .isEqualTo(SummarySurvivalSweep.ReadAt.LATEST_EVENT);
    assertThatThrownBy(() -> SummarySurvivalSweep.ReadAt.parse("latest"))
        .isInstanceOf(IllegalArgumentException.class);
  }

  // --- C11 second follow-up (#277): the pass run after each case's latest event ---------------

  private static SummarySurvivalSweep.ClaimCell passed(
      String arm, SummarySurvivalSweep.PassAt passAt) {
    return SummarySurvivalSweep.measureClaims(
        "t", arm, List.of(lateEvidenceCase()), SummarySurvivalSweep.ReadAt.LATEST_EVENT, passAt);
  }

  @Test
  void passAtQuestionNeverOffersALateClaimToTheFold() {
    var bare = passed("claims:bare-episodic", SummarySurvivalSweep.PassAt.QUESTION);
    assertThat(bare.claims()).isEqualTo(2);
    assertThat(bare.offered()).isEqualTo(1);
    assertThat(bare.casesPassedLater()).isZero();
    // The late claim was not offered, so even the control leaves it current.
    assertThat(bare.current()).isEqualTo(1);
    assertThat(bare.invalidated()).isEqualTo(1);
  }

  @Test
  void passAtLatestEventOffersEveryClaimAndTheControlFoldsThemAll() {
    var bare = passed("claims:bare-episodic", SummarySurvivalSweep.PassAt.LATEST_EVENT);
    assertThat(bare.offered()).isEqualTo(2);
    assertThat(bare.casesPassedLater()).isEqualTo(1);
    assertThat(bare.current()).isZero();
    assertThat(bare.invalidated()).isEqualTo(2);
    assertThat(bare.summariesCitingClaims()).isEqualTo(1);
    // The "before" probe runs at the pass instant, where the late claim is already valid.
    assertThat(bare.retrievableBefore()).isEqualTo(2);
    assertThat(bare.lostToPass()).isEqualTo(2);
  }

  @Test
  void passAtLatestEventLeavesEveryOfferedClaimCurrentAndUncited() {
    for (var arm : List.of("claims", "claims:spo-episodic")) {
      var cell = passed(arm, SummarySurvivalSweep.PassAt.LATEST_EVENT);
      assertThat(cell.offered()).as(arm).isEqualTo(2);
      assertThat(cell.current()).as(arm).isEqualTo(2);
      assertThat(cell.invalidated()).as(arm).isZero();
      assertThat(cell.summariesCitingClaims()).as(arm).isZero();
      assertThat(cell.retrievableBefore()).as(arm).isEqualTo(2);
      assertThat(cell.lostToPass()).as(arm).isZero();
      // The pass folded the turns, so it ran: the claims were offered and kept out.
      assertThat(cell.episodesFolded()).as(arm).isEqualTo(2);
    }
  }

  @Test
  void passAtLatestEventLeavesACaseWithoutLaterEventsWhereItWas() {
    var question =
        SummarySurvivalSweep.measureClaims(
            "t",
            "claims:bare-episodic",
            List.of(claimCase("q1")),
            SummarySurvivalSweep.ReadAt.LATEST_EVENT,
            SummarySurvivalSweep.PassAt.QUESTION);
    var latest =
        SummarySurvivalSweep.measureClaims(
            "t",
            "claims:bare-episodic",
            List.of(claimCase("q1")),
            SummarySurvivalSweep.ReadAt.LATEST_EVENT,
            SummarySurvivalSweep.PassAt.LATEST_EVENT);
    assertThat(latest.casesPassedLater()).isZero();
    assertThat(latest.offered()).isEqualTo(question.offered()).isEqualTo(2);
    assertThat(latest.current()).isEqualTo(question.current()).isZero();
    assertThat(latest.episodesFolded()).isEqualTo(question.episodesFolded());
  }

  @Test
  void thePassAtSwitchParsesItsTwoValuesAndRefusesAnyOtherOrAReadBeforeThePass() {
    assertThat(SummarySurvivalSweep.PassAt.parse(null))
        .isEqualTo(SummarySurvivalSweep.PassAt.QUESTION);
    assertThat(SummarySurvivalSweep.PassAt.parse("question"))
        .isEqualTo(SummarySurvivalSweep.PassAt.QUESTION);
    assertThat(SummarySurvivalSweep.PassAt.parse("latest-event"))
        .isEqualTo(SummarySurvivalSweep.PassAt.LATEST_EVENT);
    assertThatThrownBy(() -> SummarySurvivalSweep.PassAt.parse("latest"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () ->
                SummarySurvivalSweep.measureClaims(
                    "t",
                    "claims",
                    List.of(lateEvidenceCase()),
                    SummarySurvivalSweep.ReadAt.QUESTION,
                    SummarySurvivalSweep.PassAt.LATEST_EVENT))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("readAt");
  }
}
