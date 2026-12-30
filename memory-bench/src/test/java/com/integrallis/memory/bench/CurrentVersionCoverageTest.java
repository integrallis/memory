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

import org.junit.jupiter.api.Test;

class CurrentVersionCoverageTest {
  @Test
  void onAndOffUseActualSecuredRecallAndKeepTheStoredTextUnchanged() {
    var edit =
        new CurrentVersionCoverage.Edit("control", 1, "{} works at", "Jordan", "Acme", "Globex");
    var outcome = CurrentVersionCoverage.measure(edit, String::length);
    var off = outcome.arms().get(0);
    var on = outcome.arms().get(1);
    assertThat(off.enabled()).isFalse();
    assertThat(on.enabled()).isTrue();
    assertThat(off.served()).containsExactly(outcome.oldId());
    assertThat(on.served()).containsExactly(outcome.oldId(), outcome.newId());
    assertThat(on.metadata().getFirst()).containsEntry("currentVersion", outcome.newId());
    assertThat(on.metadata().getLast()).containsEntry("currentVersionOf", outcome.oldId());
    assertThat(on.packing()).allMatch(p -> !p.unflaggedHistorical());
    assertThat(on.packing().getLast().pair()).isTrue();
  }

  @Test
  void aSuccessorTooLargeForTheContextIsExplicitlyFlagged() {
    var edit =
        new CurrentVersionCoverage.Edit(
            "control",
            2,
            "{} works at",
            "Jordan",
            "Acme",
            "very large corrected value ".repeat(100));
    var outcome = CurrentVersionCoverage.measure(edit, String::length);
    assertThat(outcome.arms().get(0).packing().getLast().historicalOnly()).isTrue();
    assertThat(outcome.arms().get(1).packing())
        .allMatch(
            p ->
                p.empty()
                    || (p.historicalOnly()
                        && p.missingSuccessorFlag()
                        && !p.unflaggedHistorical()));
  }

  @Test
  void malformedOrUnchangedNativeEditsAreRefused() {
    assertThatThrownBy(
            () ->
                new CurrentVersionCoverage.Edit(
                    "control", 3, "no placeholder", "Jordan", "old", "new"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () -> new CurrentVersionCoverage.Edit("control", 3, "{} {}", "Jordan", "old", "new"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () ->
                new CurrentVersionCoverage.Edit(
                    "control", 3, "{} lives in", "Jordan", "same", "same"))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
