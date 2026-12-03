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
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@code expectedToFail:} on a scenario: the scenario still runs, it must fail at the named step
 * for the named cause (the status the request answered, the failed expectation's statement, and the
 * body text when given), and a scenario that passes fails the build with an instruction to remove
 * the field, so a known gap stays an executable test and cannot go stale. Checked here without a
 * server, from the field as YAML and from step failures built as {@link ScenarioRunner} builds
 * them.
 */
class ExpectedFailureTest {

  @TempDir Path dir;

  private Scenario scenario(String expectedToFail) throws IOException {
    var file = dir.resolve("ent-xx.yaml");
    Files.writeString(
        file,
        "name: ent-xx\nsource: test\nstory: a gap\n" + expectedToFail + "steps:\n  - config: {}\n");
    return Scenario.read(file);
  }

  private static final String FIELD =
      "expectedToFail:\n"
          + "  issue: \"#470\"\n"
          + "  step: 3\n"
          + "  status: 400\n"
          + "  failure: \"status 400, expected 200\"\n"
          + "  bodyContains: \"does not take [author]\"\n"
          + "  reason: the forget preview has no author field\n";

  private ExpectedFailure expected() throws IOException {
    return scenario(FIELD).expectedToFail().orElseThrow();
  }

  private static ScenarioRunner.Outcome outcome(int status, String body, String... statements) {
    return new ScenarioRunner.Outcome(
        status,
        body,
        java.util.Arrays.stream(statements)
            .map(s -> new ScenarioRunner.Assertion("status", s, ""))
            .toList());
  }

  private static ScenarioRunner.StepFailure failureAt(
      int step, ScenarioRunner.Outcome... outcomes) {
    var cause =
        outcomes.length == 1
            ? new ScenarioRunner.CheckFailed(outcomes[0], outcomes[0].describe())
            : new ParallelStep.Failed(
                "parallel",
                java.util.Arrays.stream(outcomes)
                    .<Throwable>map(o -> new ScenarioRunner.CheckFailed(o, o.describe()))
                    .toList());
    return new ScenarioRunner.StepFailure(step, "request", "ent-xx step " + step, cause);
  }

  private static final String REFUSAL =
      "{\"error\":\"forget preview does not take [author]; it takes [from, type]\"}";

  @Test
  void theFieldIsReadWithItsIssueStepStatusFailureBodyAndReason() throws IOException {
    var expected = expected();

    assertThat(expected.issue()).isEqualTo("#470");
    assertThat(expected.step()).isEqualTo(3);
    assertThat(expected.statuses()).containsExactly(400);
    assertThat(expected.failure()).isEqualTo("status 400, expected 200");
    assertThat(expected.bodyContains()).containsExactly("does not take [author]");
    assertThat(expected.reason()).isEqualTo("the forget preview has no author field");
  }

  @Test
  void aScenarioWithoutTheFieldExpectsToPass() throws IOException {
    assertThat(scenario("").expectedToFail()).isEmpty();
  }

  @Test
  void theFieldMustNameAnIssueAStepAStatusAFailureAndAReason() {
    var full = "  issue: \"#470\"\n  step: 2\n  status: 200\n  failure: f\n  reason: r\n";
    assertThatCode(() -> scenario("expectedToFail:\n" + full)).doesNotThrowAnyException();
    assertThatThrownBy(
            () -> scenario("expectedToFail:\n" + full.replace("  issue: \"#470\"\n", "")))
        .hasMessageContaining("issue");
    assertThatThrownBy(() -> scenario("expectedToFail:\n" + full.replace("\"#470\"", "\"470\"")))
        .hasMessageContaining("#<number>");
    assertThatThrownBy(() -> scenario("expectedToFail:\n" + full.replace("  step: 2\n", "")))
        .hasMessageContaining("step");
    assertThatThrownBy(() -> scenario("expectedToFail:\n" + full.replace("step: 2", "step: 0")))
        .hasMessageContaining("step");
    assertThatThrownBy(() -> scenario("expectedToFail:\n" + full.replace("  status: 200\n", "")))
        .hasMessageContaining("status");
    assertThatThrownBy(() -> scenario("expectedToFail:\n" + full.replace("  failure: f\n", "")))
        .hasMessageContaining("failure");
    assertThatThrownBy(() -> scenario("expectedToFail:\n" + full.replace("  reason: r\n", "")))
        .hasMessageContaining("reason");
  }

  @Test
  void aScenarioThatPassesFailsTheBuildAndSaysTheIssueIsFixed() throws IOException {
    assertThatThrownBy(() -> expected().judge("ent-xx", Optional.empty()))
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining("remove expectedToFail, #470 is fixed");
  }

  @Test
  void failingAtTheNamedStepForTheNamedCauseIsTheExpectedOutcome() throws IOException {
    var failure = failureAt(3, outcome(400, REFUSAL, "status 400, expected 200"));

    assertThatCode(() -> expected().judge("ent-xx", Optional.of(failure)))
        .doesNotThrowAnyException();
  }

  @Test
  void failingAtAnotherStepIsABrokenScenarioNotTheKnownGap() throws IOException {
    var failure = failureAt(1, outcome(500, "{}", "status 500, expected 201"));

    assertThatThrownBy(() -> expected().judge("ent-xx", Optional.of(failure)))
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining("expected to fail at step 3 (#470)")
        .hasMessageContaining("failed at step 1")
        .hasCause(failure);
  }

  @Test
  void theSameStatusForAnotherRefusalIsABrokenScenario() throws IOException {
    var failure =
        failureAt(
            3, outcome(400, "{\"error\":\"userId is required\"}", "status 400, expected 200"));

    assertThatThrownBy(() -> expected().judge("ent-xx", Optional.of(failure)))
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining("not as #470 expects")
        .hasMessageContaining("body containing \"does not take [author]\"");
  }

  @Test
  void anotherStatusIsABrokenScenarioEvenWhenTheBodyMatches() throws IOException {
    var failure = failureAt(3, outcome(500, REFUSAL, "status 500, expected 200"));

    assertThatThrownBy(() -> expected().judge("ent-xx", Optional.of(failure)))
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining("not as #470 expects")
        .hasMessageContaining("status 500");
  }

  @Test
  void theFailureTextMustBeAFailedExpectationNotTheEchoedBody() throws IOException {
    var expected =
        scenario(
                "expectedToFail:\n  issue: \"#471\"\n  step: 2\n  status: 200\n"
                    + "  failure: \"body contains 'sk-live'\"\n  reason: r\n")
            .expectedToFail()
            .orElseThrow();
    var echoed =
        failureAt(2, outcome(200, "{\"note\":\"body contains 'sk-live'\"}", "data has 0 elements"));
    var real = failureAt(2, outcome(200, "{}", "body contains 'sk-live'"));

    assertThatThrownBy(() -> expected.judge("ent-xx", Optional.of(echoed)))
        .isInstanceOf(AssertionError.class);
    assertThatCode(() -> expected.judge("ent-xx", Optional.of(real))).doesNotThrowAnyException();
  }

  @Test
  void aStepWithNoResponseNeverSatisfiesTheExpectation() throws IOException {
    var failure =
        new ScenarioRunner.StepFailure(
            3, "request", "ent-xx step 3: POST failed: java.net.ConnectException");

    assertThatThrownBy(() -> expected().judge("ent-xx", Optional.of(failure)))
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining("no response");
  }

  @Test
  void everyFailedSubStepOfAParallelStepMustFailForTheNamedCause() throws IOException {
    var expected =
        scenario(
                "expectedToFail:\n  issue: \"#466\"\n  step: 3\n  status: 400\n"
                    + "  failure: \"status 400, expected 201\"\n"
                    + "  bodyContains: [\"batchIndex out of range\", \"softmax input contains NaN\"]\n"
                    + "  reason: r\n")
            .expectedToFail()
            .orElseThrow();
    var race =
        outcome(400, "{\"error\":\"batchIndex out of range: 14\"}", "status 400, expected 201");
    var nan =
        outcome(
            400,
            "{\"error\":\"softmax input contains NaN at index 1\"}",
            "status 400, expected 201");
    var other = outcome(400, "{\"error\":\"userId is required\"}", "status 400, expected 201");
    var crash = outcome(500, "{\"error\":\"boom\"}", "status 500, expected 201");

    assertThatCode(() -> expected.judge("ent-xx", Optional.of(failureAt(3, race, nan))))
        .doesNotThrowAnyException();
    assertThatThrownBy(() -> expected.judge("ent-xx", Optional.of(failureAt(3, race, other))))
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining("userId is required");
    assertThatThrownBy(() -> expected.judge("ent-xx", Optional.of(failureAt(3, race, crash))))
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining("status 500");
  }

  @Test
  void anExpectedToFailScenarioWhoseStepAbortsFailsTheBuildInsteadOfSkipping() throws IOException {
    var scenario = scenario(FIELD);

    assertThatThrownBy(
            () ->
                ScenarioTest.runExpectingFailure(
                    scenario,
                    scenario.expectedToFail().orElseThrow(),
                    () -> {
                      throw new org.opentest4j.TestAbortedException("no off-loopback address");
                    }))
        .isInstanceOf(AssertionError.class)
        .isNotInstanceOf(org.opentest4j.TestAbortedException.class)
        .hasMessageContaining("a step aborted")
        .hasMessageContaining("no off-loopback address");
  }

  @Test
  void theExpectedPathRunsThroughJudge() throws IOException {
    var scenario = scenario(FIELD);
    var failure = failureAt(3, outcome(400, REFUSAL, "status 400, expected 200"));

    assertThatCode(
            () ->
                ScenarioTest.runExpectingFailure(
                    scenario,
                    scenario.expectedToFail().orElseThrow(),
                    () -> {
                      throw failure;
                    }))
        .doesNotThrowAnyException();
    assertThatThrownBy(
            () ->
                ScenarioTest.runExpectingFailure(
                    scenario, scenario.expectedToFail().orElseThrow(), () -> {}))
        .hasMessageContaining("remove expectedToFail, #470 is fixed");
    assertThat(List.of(failure.outcomes().getFirst().status())).containsExactly(400);
  }

  @Test
  void otherFailedAssertionsAreAllowedOnlyWhenTheMarkerListsThem() throws IOException {
    var field =
        "expectedToFail:\n  issue: \"#459\"\n  step: 4\n  status: 200\n"
            + "  failure: \"status 200, expected 403\"\n";
    var strict = scenario(field + "  reason: r\n").expectedToFail().orElseThrow();
    var allowing =
        scenario(field + "  alsoFailing: [\"body contains 'hiring freeze'\"]\n  reason: r\n")
            .expectedToFail()
            .orElseThrow();
    var leak =
        failureAt(
            4, outcome(200, "{}", "status 200, expected 403", "body contains 'hiring freeze'"));
    var other = failureAt(4, outcome(200, "{}", "status 200, expected 403", "data has 9 elements"));

    assertThat(allowing.alsoFailing()).containsExactly("body contains 'hiring freeze'");
    assertThat(strict.alsoFailing()).isEmpty();
    assertThatThrownBy(() -> strict.judge("ent-xx", Optional.of(leak)))
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining("body contains 'hiring freeze'");
    assertThatCode(() -> allowing.judge("ent-xx", Optional.of(leak))).doesNotThrowAnyException();
    assertThatThrownBy(() -> allowing.judge("ent-xx", Optional.of(other)))
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining("data has 9 elements");
  }

  @Test
  void aRaceWithSeveralSymptomsListsEachStatusAndText() throws IOException {
    var expected =
        scenario(
                "expectedToFail:\n  issue: \"#466\"\n  step: 1\n  status: [400, 500]\n"
                    + "  failure: \"expected 201\"\n"
                    + "  bodyContains: [\"batchIndex out of range\", \"Internal Server Error\"]\n"
                    + "  reason: r\n")
            .expectedToFail()
            .orElseThrow();
    var race =
        outcome(400, "{\"error\":\"batchIndex out of range: 3\"}", "status 400, expected 201");
    var crash = outcome(500, "{\"error\":\"Internal Server Error\"}", "status 500, expected 201");
    var unrelated = outcome(400, "{\"error\":\"userId is required\"}", "status 400, expected 201");
    var teapot = outcome(418, "{\"error\":\"Internal Server Error\"}", "status 418, expected 201");

    assertThatCode(() -> expected.judge("ent-xx", Optional.of(failureAt(1, race, crash))))
        .doesNotThrowAnyException();
    assertThatThrownBy(() -> expected.judge("ent-xx", Optional.of(failureAt(1, race, unrelated))))
        .isInstanceOf(AssertionError.class);
    assertThatThrownBy(() -> expected.judge("ent-xx", Optional.of(failureAt(1, race, teapot))))
        .isInstanceOf(AssertionError.class);
  }
}
