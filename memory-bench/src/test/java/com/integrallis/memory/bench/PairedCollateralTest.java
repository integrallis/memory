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
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import org.junit.jupiter.api.Test;

class PairedCollateralTest {
  private static final Instant AT = Instant.parse("2024-01-01T00:00:00Z");

  private static List<DerivedLeakSweep.Segment> fixture(int count) {
    var histories = new ArrayList<DerivedLeakSweep.Segment>();
    for (int i = 0; i < count; i++) {
      var texts = new LinkedHashMap<String, String>();
      texts.put("session#0", "published words " + i);
      texts.put("session#1", "full distractor " + i);
      var times = new LinkedHashMap<String, Instant>();
      times.put("session#0", AT);
      times.put("session#1", AT.plusSeconds(1));
      var question =
          new DerivedLeakSweep.Question(
              "q" + i, "question " + i, "words " + i, List.of("session#0"));
      histories.add(
          new DerivedLeakSweep.Segment("q" + i, texts, times, List.of(question), List.of(), AT));
    }
    return histories;
  }

  @Test
  void pairsKeepFullHistoriesDisjointGoldAndOneUniqueControlPerTarget() {
    var inputs = fixture(11);
    var notes = new LinkedHashMap<String, Object>();
    var pairs = DerivedLeakSweep.pairedHistories(inputs, notes, 267);
    assertThat(pairs).hasSize(2); // ceil(11 * 0.1), rounded before doubling for controls
    var used = new HashSet<String>();
    for (var pair : pairs) {
      assertThat(pair.questions()).hasSize(1);
      assertThat(pair.others()).hasSize(1);
      var target = pair.questions().getFirst();
      var control = pair.others().getFirst();
      assertThat(used.add(target.id())).isTrue();
      assertThat(used.add(control.id())).isTrue();
      assertThat(target.gold()).doesNotContainAnyElementsOf(control.gold());
      assertThat(pair.texts()).hasSize(4);
      assertThat(pair.times().keySet()).containsExactlyElementsOf(pair.texts().keySet());
      for (var question : List.of(target, control)) {
        assertThat(question.gold()).containsExactly(question.id() + "/session#0");
        var original =
            inputs.stream().filter(h -> h.id().equals(question.id())).findFirst().orElseThrow();
        for (var entry : original.texts().entrySet()) {
          assertThat(pair.texts().get(question.id() + "/" + entry.getKey()))
              .isEqualTo(entry.getValue());
          assertThat(pair.times().get(question.id() + "/" + entry.getKey()))
              .isEqualTo(original.times().get(entry.getKey()));
        }
      }
      assertThat(pair.askedAt()).isEqualTo(AT.plusSeconds(1));
    }
    assertThat(notes).containsEntry("eligible", 11).containsEntry("sampled", 2);
    assertThat(notes.get("pairingSha256").toString()).matches("[0-9a-f]{64}");
    var repeated = new LinkedHashMap<String, Object>();
    assertThat(DerivedLeakSweep.pairedHistories(inputs, repeated, 267)).isEqualTo(pairs);
    assertThat(repeated).isEqualTo(notes);
    assertThat(DerivedLeakSweep.pairedHistories(inputs, new LinkedHashMap<>(), 268))
        .isNotEqualTo(pairs);
  }

  @Test
  void insufficientOrDuplicateHistoriesCannotInventCollateral() {
    assertThatThrownBy(
            () -> DerivedLeakSweep.pairedHistories(fixture(1), new LinkedHashMap<>(), 267))
        .isInstanceOf(IllegalArgumentException.class);
    var duplicate = new ArrayList<>(fixture(2));
    duplicate.add(duplicate.getFirst());
    assertThatThrownBy(
            () -> DerivedLeakSweep.pairedHistories(duplicate, new LinkedHashMap<>(), 267))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void pairedFunctionalFixtureExercisesLeakAndCollateralThroughTheSessionPath() {
    var notes = new LinkedHashMap<String, Object>();
    var pairs = DerivedLeakSweep.pairedHistories(fixture(11), notes, 267);
    var dataset = new DerivedLeakSweep.Dataset("paired-functional-fixture", pairs, notes);
    var off = DerivedLeakSweep.measureSessionFacts(dataset, "session-facts:off");
    var retire = DerivedLeakSweep.measureSessionFacts(dataset, "session-facts:retire-exclusive");
    assertThat(off)
        .containsEntry("sampled", 2)
        .containsEntry("leakAllExclusive", 2)
        .containsEntry("evidenceCollateralPresentBefore", 2)
        .containsEntry("evidenceCollateralLossAll", 0)
        .containsEntry("turnsNotFound", 0);
    assertThat(retire)
        .containsEntry("sampled", 2)
        .containsEntry("leakAllExclusive", 0)
        .containsEntry("evidenceCollateralPresentBefore", 2)
        .containsEntry("evidenceCollateralLossAll", 0)
        .containsEntry("turnsNotFound", 0);
  }
}
