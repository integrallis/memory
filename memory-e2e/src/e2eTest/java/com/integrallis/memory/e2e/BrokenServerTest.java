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
 * The suite can fail (#186, "each scenario was shown red against a deliberately broken server"): an
 * isolation product story run by the real {@link ScenarioRunner} against the real bootJar, first
 * through a {@link FaultProxy} that applies no fault (it must pass, and every request must have
 * gone through the proxy), then through one applying a fault that reverts #175: a by-id route finds
 * the record by its id alone and acts on it for another user. Each broken run must fail, and fail
 * at the step the #175 fix guards, with the status the defect produces; failing anywhere else, or
 * passing, fails this test. A harness that fails everything fails the control; a harness that
 * cannot see the defect fails the broken run.
 *
 * <p>Two stories: {@code 08-isolation-agents.yaml} with the whole defect, and {@code
 * 07-isolation-users-and-tenants.yaml}, the dedicated #175 scenario, once per half of it (#598). A
 * run stops at its first failing step, so the whole defect shows only the GET half; the PUT and
 * DELETE halves each get a fault of their own, under which the reads before them still hold. The
 * control run and each broken run start a server of their own, on an empty data directory, so no
 * run sees another's records and the outcomes do not depend on the order of the faults.
 *
 * <p>Each outcome is written as a record ({@link #record}) and compared with the committed one
 * under {@code src/e2eTest/resources/broken-server/}, so the committed record is what a run
 * produced: a changed outcome fails this test until the record is regenerated from the run.
 */
class BrokenServerTest {

  /** One broken run: the fault applied and how the story must fail under it. */
  record Case(FaultProxy.Fault fault, ExpectedFailure expected) {}

  static final String AGENTS = "08-isolation-agents.yaml";

  static final String USERS_AND_TENANTS = "07-isolation-users-and-tenants.yaml";

  /** What the #175 defect does to the isolation story, as {@link ExpectedFailure} judges it. */
  static final Case AGENTS_175 =
      new Case(
          FaultProxy.Fault.BY_ID_IGNORES_CALLER,
          new ExpectedFailure(
              "#175",
              7,
              List.of(200),
              "status 200, expected 404",
              List.of(),
              List.of(),
              "with by-id routes ignoring the caller, another user's GET reads dana's memory"));

  /** The #175 GET, PUT and DELETE halves, each shown red in the dedicated scenario (#598). */
  static final List<Case> USERS_AND_TENANTS_175 =
      List.of(
          new Case(
              FaultProxy.Fault.BY_ID_IGNORES_CALLER,
              new ExpectedFailure(
                  "#175",
                  3,
                  List.of(200),
                  "status 200, expected 404",
                  List.of(),
                  List.of("body contains 'salary'"),
                  "with by-id routes ignoring the caller, mallory's GET reads grace's memory")),
          new Case(
              FaultProxy.Fault.BY_ID_PUT_IGNORES_CALLER,
              new ExpectedFailure(
                  "#175",
                  7,
                  List.of(200),
                  "status 200, expected 404",
                  List.of(),
                  List.of(),
                  "with the by-id PUT ignoring the caller, mallory supersedes grace's memory")),
          new Case(
              FaultProxy.Fault.BY_ID_DELETE_IGNORES_CALLER,
              new ExpectedFailure(
                  "#175",
                  9,
                  List.of(200),
                  "status 200, expected 404",
                  List.of(),
                  List.of(),
                  "with the by-id DELETE ignoring the caller, mallory retires grace's memory")));

  @Test
  void theIsolationStoryPassesUnbrokenAndFailsAtTheCrossUserReadWithTheIssue175FaultApplied() {
    runStory(AGENTS, List.of(AGENTS_175));
  }

  @Test
  void theUsersAndTenantsStoryFailsAtTheCrossUserGetPutAndDeleteEachWithItsHalfOfIssue175() {
    runStory(USERS_AND_TENANTS, USERS_AND_TENANTS_175);
  }

  /**
   * Review of #638: an outcome must not depend on which faults ran before it. Run in the reverse
   * order, each fault fails at the same step and produces the same committed record.
   */
  @Test
  void theUsersAndTenantsOutcomesDoNotDependOnTheOrderTheFaultsRunIn() {
    runStory(USERS_AND_TENANTS, USERS_AND_TENANTS_175.reversed());
  }

  private static void runStory(String file, List<Case> cases) {
    E2eSettings.scenarioFilter()
        .filter(filter -> !selects(filter, file))
        .ifPresent(filter -> Assumptions.abort("not selected by -Pe2e.scenario=" + filter));
    var scenario = Scenario.read(scenarioFile(file));
    int controlForwarded;
    var seen = new java.util.HashSet<String>();
    try (var server = RunningServer.start("broken-server-" + scenario.name(), scenario.env());
        var control = FaultProxy.start(FaultProxy.Fault.NONE, server::port)) {
      new ScenarioRunner(scenario, server, control.client(server.client().token())).run();
      controlForwarded = control.forwarded();
      seen.addAll(control.written());
      assertThat(controlForwarded)
          .as("every step's request went through the pass-through proxy")
          .isEqualTo(scenario.steps().size());
    }
    for (var each : cases) {
      // Each broken run on a server of its own (review of #638): runs sharing one store acted on
      // one record, because a repeated write of the same text answers the earlier record's id, so
      // an outcome depended on which faults ran before it.
      Optional<ScenarioRunner.StepFailure> failed;
      int rewritten;
      try (var server =
              RunningServer.start(
                  "broken-server-" + scenario.name() + "-" + each.fault().name(), scenario.env());
          var broken = FaultProxy.start(each.fault(), server::port)) {
        try {
          new ScenarioRunner(scenario, server, broken.client(server.client().token())).run();
          failed = Optional.empty();
        } catch (ScenarioRunner.StepFailure failure) {
          failed = Optional.of(failure);
        }
        rewritten = broken.rewritten();
        assertThat(broken.written())
            .as("%s acted on no memory an earlier run wrote", each.fault())
            .isNotEmpty()
            .doesNotContainAnyElementsOf(seen);
        seen.addAll(broken.written());
      }
      assertThat(failed)
          .as(
              "%s must fail against a server with %s; passing means the suite cannot see that"
                  + " defect",
              file, each.fault().description())
          .isPresent();
      each.expected().judge(scenario.name(), failed);
      assertThat(rewritten)
          .as("%s changed the identity of exactly the request that failed", each.fault())
          .isEqualTo(1);

      var name = recordName(file, each.fault());
      var record = record(file, scenario, each, controlForwarded, failed.get());
      try {
        var written = E2eSettings.workDir().resolve(name);
        Files.createDirectories(written.getParent());
        Files.writeString(written, record);
        System.out.printf("[e2e] broken-server record written to %s:%n%s", written, record);
        assertThat(committedRecord(name))
            .as(
                "the committed record src/e2eTest/resources/%s must be the one this run produced;"
                    + " regenerate it by copying %s over it",
                name, written)
            .isEqualTo(record);
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
    }
  }

  /** The committed record of one story under one fault. */
  static String recordName(String file, FaultProxy.Fault fault) {
    return "broken-server/" + file.replaceFirst("\\.yaml$", "") + "." + fault.name() + ".txt";
  }

  private static boolean selects(String filter, String file) {
    return java.util.Arrays.stream(filter.split(","))
        .map(String::strip)
        .anyMatch(part -> file.contains(part) || "broken-server".contains(part));
  }

  private static Path scenarioFile(String file) {
    try {
      return Path.of(BrokenServerTest.class.getResource("/scenarios/" + file).toURI());
    } catch (URISyntaxException e) {
      throw new IllegalStateException(e);
    }
  }

  private static String committedRecord(String name) throws IOException {
    try (var in = BrokenServerTest.class.getResourceAsStream("/" + name)) {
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
      String file,
      Scenario scenario,
      Case each,
      int controlForwarded,
      ScenarioRunner.StepFailure failure) {
    var fault = each.fault();
    var expected = each.expected();
    var step = scenario.steps().get(failure.step() - 1);
    var out = new StringBuilder();
    out.append(
        "# memory-e2e broken-server record (#186). Written by BrokenServerTest; do not edit.\n");
    out.append("scenario: ").append(file).append(" (").append(scenario.name()).append(")\n");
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
        .append(expected.issue())
        .append(" at step ")
        .append(expected.step())
        .append(", ")
        .append(expected.expectation())
        .append('\n');
    return out.toString();
  }
}
