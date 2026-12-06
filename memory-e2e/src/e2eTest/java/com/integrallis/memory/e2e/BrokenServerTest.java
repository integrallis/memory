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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * The suite can fail (#186, "each scenario was shown red against a deliberately broken server"):
 * the isolation product story, {@code 08-isolation-agents.yaml}, run by the real {@link
 * ScenarioRunner} against the real bootJar, first through a {@link FaultProxy} that applies no
 * fault (it must pass, and every request must have gone through the proxy), then through one
 * applying {@link FaultProxy.Fault#BY_ID_IGNORES_CALLER}, the #175 defect: a by-id read finds the
 * record by its id alone and answers it to another user. That run must fail, and fail at the step
 * the #175 fix guards, with the status the defect produces; failing anywhere else, or passing,
 * fails this test. A harness that fails everything fails the control; a harness that cannot see the
 * defect fails the broken run.
 *
 * <p>The outcome is written as a record ({@link #record}) and compared with the committed one under
 * {@code src/e2eTest/resources/broken-server/}, so the committed record is what a run produced: a
 * changed outcome fails this test until the record is regenerated from the run.
 */
class BrokenServerTest {

  static final String SCENARIO = "08-isolation-agents.yaml";

  /** What the #175 defect does to the isolation story, as {@link ExpectedFailure} judges it. */
  static final ExpectedFailure ISSUE_175 =
      new ExpectedFailure(
          "#175",
          7,
          List.of(200),
          "status 200, expected 404",
          List.of(),
          List.of(),
          "with by-id routes ignoring the caller, another user's GET reads dana's memory");

  static final String RECORD = "broken-server/08-isolation-agents.BY_ID_IGNORES_CALLER.txt";

  @Test
  void theIsolationStoryPassesUnbrokenAndFailsAtTheCrossUserReadWithTheIssue175FaultApplied() {
    E2eSettings.scenarioFilter()
        .filter(filter -> !selects(filter))
        .ifPresent(filter -> Assumptions.abort("not selected by -Pe2e.scenario=" + filter));
    var scenario = Scenario.read(scenarioFile());
    try (var server = RunningServer.start("broken-server-" + scenario.name(), scenario.env())) {
      int controlForwarded;
      try (var control = FaultProxy.start(FaultProxy.Fault.NONE, server::port)) {
        new ScenarioRunner(scenario, server, control.client(server.client().token())).run();
        controlForwarded = control.forwarded();
        assertThat(controlForwarded)
            .as("every step's request went through the pass-through proxy")
            .isEqualTo(scenario.steps().size());
      }

      Optional<ScenarioRunner.StepFailure> failed;
      int rewritten;
      try (var broken = FaultProxy.start(FaultProxy.Fault.BY_ID_IGNORES_CALLER, server::port)) {
        try {
          new ScenarioRunner(scenario, server, broken.client(server.client().token())).run();
          failed = Optional.empty();
        } catch (ScenarioRunner.StepFailure failure) {
          failed = Optional.of(failure);
        }
        rewritten = broken.rewritten();
      }
      assertThat(failed)
          .as(
              "%s must fail against a server whose by-id routes ignore the caller (#175 reverted);"
                  + " passing means the suite cannot see that defect",
              SCENARIO)
          .isPresent();
      ISSUE_175.judge(scenario.name(), failed);
      assertThat(rewritten)
          .as("the fault changed the identity of exactly the request that failed")
          .isEqualTo(1);

      var record =
          record(scenario, FaultProxy.Fault.BY_ID_IGNORES_CALLER, controlForwarded, failed.get());
      var written = E2eSettings.workDir().resolve(RECORD);
      Files.createDirectories(written.getParent());
      Files.writeString(written, record);
      System.out.printf("[e2e] broken-server record written to %s:%n%s", written, record);
      assertThat(committedRecord())
          .as(
              "the committed record src/e2eTest/resources/%s must be the one this run produced;"
                  + " regenerate it by copying %s over it",
              RECORD, written)
          .isEqualTo(record);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static boolean selects(String filter) {
    return java.util.Arrays.stream(filter.split(","))
        .map(String::strip)
        .anyMatch(part -> SCENARIO.contains(part) || "broken-server".contains(part));
  }

  private static Path scenarioFile() {
    try {
      return Path.of(BrokenServerTest.class.getResource("/scenarios/" + SCENARIO).toURI());
    } catch (URISyntaxException e) {
      throw new IllegalStateException(e);
    }
  }

  private static String committedRecord() throws IOException {
    try (var in = BrokenServerTest.class.getResourceAsStream("/" + RECORD)) {
      return in == null
          ? "(no committed record)"
          : new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  /**
   * The outcome as committed: deterministic (no ids, ports or times), and quoting the failed
   * expectations as the runner stated them, never the response body.
   */
  static String record(
      Scenario scenario,
      FaultProxy.Fault fault,
      int controlForwarded,
      ScenarioRunner.StepFailure failure) {
    var step = scenario.steps().get(failure.step() - 1);
    var out = new StringBuilder();
    out.append(
        "# memory-e2e broken-server record (#186). Written by BrokenServerTest; do not edit.\n");
    out.append("scenario: ").append(SCENARIO).append(" (").append(scenario.name()).append(")\n");
    out.append("story: ").append(scenario.story()).append('\n');
    out.append("fault: ")
        .append(fault.name())
        .append(" - ")
        .append(fault.description())
        .append('\n');
    out.append("control (no fault, same proxy): passed, ")
        .append(scenario.steps().size())
        .append(" steps, ")
        .append(controlForwarded)
        .append(" requests forwarded\n");
    out.append("broken: failed at step ")
        .append(failure.step())
        .append(" (")
        .append(failure.kind())
        .append(")\n");
    out.append("  step note: ").append(step.path("note").asText("(none)")).append('\n');
    for (var outcome : failure.outcomes()) {
      out.append("  failed: ").append(outcome.describe()).append('\n');
    }
    out.append("  judged as: ")
        .append(ISSUE_175.issue())
        .append(" at step ")
        .append(ISSUE_175.step())
        .append(", ")
        .append(ISSUE_175.expectation())
        .append('\n');
    return out.toString();
  }
}
