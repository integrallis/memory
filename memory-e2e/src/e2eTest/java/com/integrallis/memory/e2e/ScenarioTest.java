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

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Every scenario under {@code src/e2eTest/resources/scenarios}, each against its own freshly
 * started server. A scenario marked {@code blocked} is reported as skipped with its reason, so it
 * stays visible in the count instead of disappearing. So is one marked {@code slow}, unless the run
 * includes slow scenarios ({@code -Pe2e.slow=true}); {@code -Pe2e.slow=only} runs the slow ones
 * alone ({@link SlowMode}). One marked {@code expectedToFail} names a known gap by its issue: it
 * runs, must fail at the step it names, and fails the build when it passes ({@link
 * ExpectedFailure}).
 */
class ScenarioTest {

  static Stream<Scenario> scenarios() {
    try {
      var url = ScenarioTest.class.getResource("/scenarios");
      assertThat(url).as("scenarios directory on the e2eTest classpath").isNotNull();
      var dir = Path.of(url.toURI());
      var filter = E2eSettings.scenarioFilter();
      try (var all = Files.list(dir)) {
        var yaml = all.filter(f -> f.getFileName().toString().endsWith(".yaml")).toList();
        // Every file, before the filter: a shared number fails every run, not only a full one.
        Scenario.requireUniqueNumbers(yaml);
        var list =
            yaml.stream()
                .filter(f -> filter.map(s -> selected(f, s)).orElse(true))
                .sorted()
                .map(Scenario::read)
                .filter(E2eSettings.slowMode()::selects)
                .toList();
        assertThat(list).as("scenarios selected").isNotEmpty();
        return list.stream();
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    } catch (URISyntaxException e) {
      throw new IllegalStateException(e);
    }
  }

  /** Selected when the file name contains any of the comma-separated parts of the filter. */
  private static boolean selected(Path file, String filter) {
    var name = file.getFileName().toString();
    return java.util.Arrays.stream(filter.split(",")).map(String::strip).anyMatch(name::contains);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("scenarios")
  void scenario(Scenario scenario) {
    System.out.printf(
        "%n[e2e] ==== %s%n[e2e] story:  %s%n[e2e] source: %s%n",
        scenario.name(), scenario.story(), scenario.source());
    scenario
        .blocked()
        .ifPresent(reason -> Assumptions.abort("blocked on the shipped server: " + reason));
    scenario
        .slow()
        .filter(reason -> !E2eSettings.slowMode().runs(scenario))
        .ifPresent(
            reason -> Assumptions.abort("slow, run with -Pe2e.slow=true to include it: " + reason));
    try (var server = RunningServer.start(scenario.name(), scenario.env(), scenario.principals())) {
      try {
        var expected = scenario.expectedToFail();
        if (expected.isPresent()) {
          runExpectingFailure(
              scenario, expected.get(), () -> new ScenarioRunner(scenario, server).run());
        } else {
          new ScenarioRunner(scenario, server).run();
        }
      } catch (org.opentest4j.TestAbortedException skipped) {
        // A step found nothing it could check on this machine and said why: a skip, not a failure.
        throw skipped;
      } catch (AssertionError | RuntimeException e) {
        throw new AssertionError(
            "Broken promise in "
                + scenario.file().getFileName()
                + ": "
                + scenario.story()
                + "\n"
                + e.getMessage()
                + "\n"
                + server.describeLogs(),
            e);
      }
    }
  }

  /**
   * Runs a scenario that names a known gap ({@link ExpectedFailure}): it must fail at the step and
   * for the cause its issue names, and passing fails the build so the field is removed once the gap
   * is fixed. A step that aborts (a skip) is a harness error here, never a skip: a gap that is not
   * exercised is not evidence. The actual failure is printed, so each gap's cause is in the log.
   */
  static void runExpectingFailure(Scenario scenario, ExpectedFailure expected, Runnable run) {
    Optional<ScenarioRunner.StepFailure> failed;
    try {
      run.run();
      failed = Optional.empty();
    } catch (ScenarioRunner.StepFailure failure) {
      failed = Optional.of(failure);
    } catch (org.opentest4j.TestAbortedException aborted) {
      throw new AssertionError(
          scenario.name()
              + " is expectedToFail ("
              + expected.issue()
              + ") but a step aborted instead of running to the failure: "
              + aborted.getMessage(),
          aborted);
    }
    expected.judge(scenario.name(), failed);
    System.out.printf(
        "[e2e] %s failed at step %d as expected (%s: %s)%n[e2e]   actual failure: %s%n",
        scenario.name(),
        expected.step(),
        expected.issue(),
        expected.reason(),
        failed.orElseThrow().getMessage());
  }
}
