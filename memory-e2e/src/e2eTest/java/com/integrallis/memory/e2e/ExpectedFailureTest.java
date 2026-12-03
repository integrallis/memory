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
package com.integrallis.memory.e2e;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@code expectedToFail:} on a scenario: the scenario still runs, it must fail at the step and with
 * the failure the field names, and a scenario that passes fails the build with an instruction to
 * remove the field, so a known gap stays an executable test and cannot go stale. Checked here
 * without a server, from the field as YAML and from step failures built the way {@link
 * ScenarioRunner} builds them.
 */
class ExpectedFailureTest {

  @TempDir Path dir;

  private Scenario scenario(String expectedToFail) throws IOException {
    var file = dir.resolve("ent-xx.yaml");
    Files.writeString(
        file,
        "name: ent-xx\nsource: test\nstory: a gap\n"
            + expectedToFail
            + "steps:\n  - config: {}\n");
    return Scenario.read(file);
  }

  private static final String FIELD =
      "expectedToFail:\n"
          + "  issue: \"#470\"\n"
          + "  step: 3\n"
          + "  failure: \"body contains 'sk-live'\"\n"
          + "  reason: secrets are stored and served verbatim\n";

  @Test
  void theFieldIsReadWithItsIssueStepFailureAndReason() throws IOException {
    var expected = scenario(FIELD).expectedToFail().orElseThrow();

    assertThat(expected.issue()).isEqualTo("#470");
    assertThat(expected.step()).isEqualTo(3);
    assertThat(expected.failure()).contains("body contains 'sk-live'");
    assertThat(expected.reason()).isEqualTo("secrets are stored and served verbatim");
  }

  @Test
  void aScenarioWithoutTheFieldExpectsToPass() throws IOException {
    assertThat(scenario("").expectedToFail()).isEmpty();
  }

  @Test
  void theFieldMustNameAnIssueAStepAndAReason() {
    assertThatThrownBy(() -> scenario("expectedToFail:\n  step: 2\n  reason: r\n"))
        .hasMessageContaining("issue");
    assertThatThrownBy(() -> scenario("expectedToFail:\n  issue: \"470\"\n  step: 2\n  reason: r\n"))
        .hasMessageContaining("#<number>");
    assertThatThrownBy(() -> scenario("expectedToFail:\n  issue: \"#470\"\n  reason: r\n"))
        .hasMessageContaining("step");
    assertThatThrownBy(() -> scenario("expectedToFail:\n  issue: \"#470\"\n  step: 0\n  reason: r\n"))
        .hasMessageContaining("step");
    assertThatThrownBy(() -> scenario("expectedToFail:\n  issue: \"#470\"\n  step: 2\n"))
        .hasMessageContaining("reason");
  }

  @Test
  void aScenarioThatPassesFailsTheBuildAndSaysTheIssueIsFixed() throws IOException {
    var expected = scenario(FIELD).expectedToFail().orElseThrow();

    assertThatThrownBy(() -> expected.judge("ent-xx", Optional.empty()))
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining("remove expectedToFail, #470 is fixed");
  }

  @Test
  void failingAtTheNamedStepWithTheNamedFailureIsTheExpectedOutcome() throws IOException {
    var expected = scenario(FIELD).expectedToFail().orElseThrow();
    var failure =
        new ScenarioRunner.StepFailure(
            3, "recall", "ent-xx step 3 (recall): body contains 'sk-live-4f9c'");

    assertThatCode(() -> expected.judge("ent-xx", Optional.of(failure))).doesNotThrowAnyException();
  }

  @Test
  void failingAtAnotherStepIsABrokenScenarioNotTheKnownGap() throws IOException {
    var expected = scenario(FIELD).expectedToFail().orElseThrow();
    var failure =
        new ScenarioRunner.StepFailure(1, "remember", "ent-xx step 1 (remember): status 500");

    assertThatThrownBy(() -> expected.judge("ent-xx", Optional.of(failure)))
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining("expected to fail at step 3 (#470)")
        .hasMessageContaining("failed at step 1")
        .hasMessageContaining("status 500")
        .hasCause(failure);
  }

  @Test
  void failingAtTheNamedStepForAnotherReasonIsABrokenScenario() throws IOException {
    var expected = scenario(FIELD).expectedToFail().orElseThrow();
    var failure = new ScenarioRunner.StepFailure(3, "recall", "ent-xx step 3 (recall): status 404");

    assertThatThrownBy(() -> expected.judge("ent-xx", Optional.of(failure)))
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining("not with \"body contains 'sk-live'\"")
        .hasMessageContaining("status 404");
  }

  @Test
  void withoutAFailureTextAnyFailureAtTheNamedStepIsExpected() throws IOException {
    var expected =
        scenario("expectedToFail:\n  issue: \"#471\"\n  step: 2\n  reason: r\n")
            .expectedToFail()
            .orElseThrow();
    var failure = new ScenarioRunner.StepFailure(2, "get", "ent-xx step 2 (get): status 200");

    assertThatCode(() -> expected.judge("ent-xx", Optional.of(failure))).doesNotThrowAnyException();
  }
}
