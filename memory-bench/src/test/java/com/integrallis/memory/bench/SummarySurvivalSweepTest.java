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
}
