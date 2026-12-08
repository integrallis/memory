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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * One deliberately broken fault per product story (#186, owner decision 2026-12-06), beside the
 * isolation story's in {@link BrokenServerTest}. Each case runs its story's scenario with the real
 * {@link ScenarioRunner} against the real bootJar, first through a {@link FaultProxy} applying no
 * fault (it must pass, and every request must have gone through the proxy), then, on a fresh server
 * of its own so that nothing the control run wrote is in it, with the story's fault applied. That
 * run must fail at the step that guards the story, as the case's {@link ExpectedFailure} states it;
 * passing, or failing anywhere else or for another reason, fails this test. The fault changed
 * exactly as many requests or answers as the case says, so a fault that never fired cannot be what
 * made the run fail.
 *
 * <p>Each fault but one is a {@link FaultProxy.Fault}: the server is the real, unmodified bootJar
 * and the defect lives only in the proxy. The restart story's fault is the data directory emptied
 * while the server is stopped ({@code restart: {wipe: true}}, as {@code
 * 51-without-a-floor-a-wiped-data-dir-is-empty.yaml} uses it): what a server that never made its
 * writes durable presents after a restart. It is applied to the scenario's restart steps by this
 * test; the scenario file is not changed.
 *
 * <p>The cache faults and the wipe model regressions the server cannot have today: it keeps no
 * recall cache, and ProjectionController renders every request afresh. They stand for the class of
 * defect each story promises against, should such a layer be added.
 *
 * <p>Each outcome is written as a record and compared with the committed one under {@code
 * src/e2eTest/resources/broken-server/}, so a committed record is what a run produced.
 */
class BrokenStoriesTest {

  /** Steps that send no request through the proxy (ScenarioRunner execute). */
  private static final Set<String> NO_REQUEST = Set.of("restart");

  /** A record id, masked so that a record is the same on every run. */
  private static final Pattern ID =
      Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");

  /**
   * One story's broken run.
   *
   * @param scenario the story's scenario file
   * @param fault the fault's name, as the record states it
   * @param description what the fault does, as the record states it
   * @param proxyFault the fault the proxy applies; {@link FaultProxy.Fault#NONE} when the fault is
   *     applied to the scenario instead
   * @param breakScenario the scenario as the broken run runs it; the identity for proxy faults
   * @param followsServerToken whether the proxy sends the server's current token (for a run that
   *     empties the data directory, and with it the server's generated token)
   * @param rewritten the requests and answers the proxy fault changes before the run fails
   * @param expected how the broken run fails
   */
  record Case(
      String scenario,
      String fault,
      String description,
      FaultProxy.Fault proxyFault,
      UnaryOperator<Scenario> breakScenario,
      boolean followsServerToken,
      int rewritten,
      ExpectedFailure expected) {

    static Case proxy(
        String scenario, FaultProxy.Fault fault, int rewritten, ExpectedFailure expected) {
      return new Case(
          scenario,
          fault.name(),
          fault.description(),
          fault,
          UnaryOperator.identity(),
          false,
          rewritten,
          expected);
    }

    String record() {
      return "broken-server/" + scenario.replace(".yaml", "") + "." + fault + ".txt";
    }

    @Override
    public String toString() {
      return scenario + " with " + fault;
    }
  }

  static Stream<Case> cases() {
    return Stream.of(
        Case.proxy(
            "01-remember-and-recall.yaml",
            FaultProxy.Fault.RECALL_RANK_INVERTED,
            1,
            new ExpectedFailure(
                "#186",
                4,
                List.of(200),
                "'Jordan prefers to be contacted by email' is not in the top 1",
                List.of(),
                List.of(),
                "with the ranking inverted, the semantic question no longer brings Jordan's"
                    + " memory back first")),
        Case.proxy(
            "02-correction-supersedes.yaml",
            FaultProxy.Fault.RECALL_CACHE_NEVER_INVALIDATED,
            1,
            new ExpectedFailure(
                "#186",
                4,
                List.of(200),
                "'fifth floor' is not in the top 1",
                List.of(),
                List.of("body contains 'third floor'"),
                "with recall cached across the correction, the old reading still answers")),
        Case.proxy(
            "03-contradiction-review-resolve.yaml",
            FaultProxy.Fault.TRUST_RULES_NOT_APPLIED,
            2,
            new ExpectedFailure(
                "#186",
                2,
                List.of(201),
                "body does not contain 'did not supersede",
                List.of(),
                List.of(),
                "with the trust rules not applied, the web-scrape claim supersedes the hr-system"
                    + " one instead of waiting for review")),
        Case.proxy(
            "04-event-closes-validity.yaml",
            FaultProxy.Fault.EVENT_DATED_IN_THE_FUTURE,
            2,
            new ExpectedFailure(
                "#186",
                6,
                List.of(200),
                "body contains 'release-7 branch'",
                List.of(),
                List.of(),
                "with the event dated in 2100, the claim it closed is still recalled now")),
        Case.proxy(
            "06-dream-proposal-accept-and-stale.yaml",
            FaultProxy.Fault.STALE_ACCEPT_ANSWERS_OK,
            1,
            new ExpectedFailure(
                "#186",
                9,
                List.of(200),
                "status 200, expected 409",
                List.of(),
                List.of(),
                "with a stale accept answered 200, a proposal made before the memory moved looks"
                    + " accepted")),
        Case.proxy(
            "09-projection-reflects-a-write.yaml",
            FaultProxy.Fault.PROJECTION_CACHE_NEVER_INVALIDATED,
            1,
            new ExpectedFailure(
                "#186",
                6,
                List.of(200),
                "body does not contain 'mem-",
                List.of(),
                List.of("body contains 'mem-"),
                "with the projection cached across the correction, MEMORY.md still shows the old"
                    + " reading")),
        new Case(
            "10-restart-keeps-everything.yaml",
            "RESTART_LOSES_THE_DATA_DIRECTORY",
            "the data directory is emptied while the server is stopped (restart: {wipe: true}), as"
                + " a server that never made its writes durable presents after a restart",
            FaultProxy.Fault.NONE,
            BrokenStoriesTest::wipedAtEveryRestart,
            true,
            0,
            new ExpectedFailure(
                "#186",
                7,
                List.of(200),
                "'passport expires in August 2031' is not in the top 1",
                List.of(),
                List.of(),
                "with nothing durable, the restarted server no longer recalls the passport")));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("cases")
  void eachStoryPassesUnbrokenAndFailsAtItsGuardingStepWithItsFaultApplied(Case broken) {
    E2eSettings.scenarioFilter()
        .filter(filter -> !selects(filter, broken.scenario()))
        .ifPresent(filter -> Assumptions.abort("not selected by -Pe2e.scenario=" + filter));
    var scenario = Scenario.read(scenarioFile(broken.scenario()));
    var requests =
        (int) scenario.steps().stream().filter(step -> !NO_REQUEST.contains(kindOf(step))).count();
    int controlForwarded;
    try (var server = RunningServer.start("control-" + scenario.name(), scenario.env());
        var control = FaultProxy.start(FaultProxy.Fault.NONE, server::port)) {
      new ScenarioRunner(scenario, server, control.client(server.client().token())).run();
      controlForwarded = control.forwarded();
      assertThat(controlForwarded)
          .as("every step's request went through the pass-through proxy")
          .isEqualTo(requests);
    }
    // The broken run starts on a server of its own, so nothing the control run wrote is in it.
    Optional<ScenarioRunner.StepFailure> failed;
    int rewritten;
    try (var server = RunningServer.start("broken-" + scenario.name(), scenario.env());
        var proxy =
            broken.followsServerToken()
                ? FaultProxy.start(broken.proxyFault(), server::port, () -> server.client().token())
                : FaultProxy.start(broken.proxyFault(), server::port)) {
      try {
        new ScenarioRunner(
                broken.breakScenario().apply(scenario),
                server,
                proxy.client(server.client().token()))
            .run();
        failed = Optional.empty();
      } catch (ScenarioRunner.StepFailure failure) {
        failed = Optional.of(failure);
      }
      rewritten = proxy.rewritten();
    }
    try {
      assertThat(failed)
          .as(
              "%s must fail with %s applied; passing means the suite cannot see that defect",
              broken.scenario(), broken.fault())
          .isPresent();
      broken.expected().judge(scenario.name(), failed);
      assertThat(rewritten)
          .as("the fault changed exactly the requests and answers the case names")
          .isEqualTo(broken.rewritten());

      var record =
          record(
              broken.scenario(),
              scenario,
              broken.fault(),
              broken.description(),
              controlForwarded,
              failed.get(),
              broken.expected());
      var written = E2eSettings.workDir().resolve(broken.record());
      Files.createDirectories(written.getParent());
      Files.writeString(written, record);
      System.out.printf("[e2e] broken-server record written to %s:%n%s", written, record);
      assertThat(committed(broken.record()))
          .as(
              "the committed record src/e2eTest/resources/%s must be the one this run produced;"
                  + " regenerate it by copying %s over it",
              broken.record(), written)
          .isEqualTo(record);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** The scenario with {@code wipe: true} added to every restart step. */
  static Scenario wipedAtEveryRestart(Scenario scenario) {
    var steps = new ArrayList<JsonNode>();
    for (var step : scenario.steps()) {
      if (kindOf(step).equals("restart")) {
        var copy = (ObjectNode) step.deepCopy();
        var args =
            copy.get("restart") instanceof ObjectNode given
                ? given
                : ServerClient.JSON.createObjectNode();
        args.put("wipe", true);
        copy.set("restart", args);
        steps.add(copy);
      } else {
        steps.add(step);
      }
    }
    return new Scenario(
        scenario.file(),
        scenario.name(),
        scenario.source(),
        scenario.story(),
        scenario.blocked(),
        scenario.slow(),
        scenario.env(),
        scenario.config(),
        List.copyOf(steps),
        scenario.expectedToFail(),
        scenario.principals());
  }

  /** A step's kind: its one field that is not note, expect, save, as, retry or headers. */
  private static String kindOf(JsonNode step) {
    var kinds = new ArrayList<String>();
    step.fieldNames()
        .forEachRemaining(
            name -> {
              if (!Set.of("note", "expect", "save", "as", "retry").contains(name)) {
                kinds.add(name);
              }
            });
    return kinds.size() == 1 ? kinds.getFirst() : String.join(",", kinds);
  }

  private static boolean selects(String filter, String scenario) {
    return java.util.Arrays.stream(filter.split(","))
        .map(String::strip)
        .anyMatch(part -> scenario.contains(part) || "broken-server".contains(part));
  }

  private static Path scenarioFile(String scenario) {
    try {
      return Path.of(BrokenStoriesTest.class.getResource("/scenarios/" + scenario).toURI());
    } catch (URISyntaxException e) {
      throw new IllegalStateException(e);
    }
  }

  private static String committed(String record) throws IOException {
    try (var in = BrokenStoriesTest.class.getResourceAsStream("/" + record)) {
      return in == null
          ? "(no committed record)"
          : new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  /** A top-k expectation's statement, as ScenarioRunner checkTop words it. */
  private static final Pattern TOP = Pattern.compile("^'(.*)' is not in the top [0-9]+$");

  /**
   * An outcome as {@link ScenarioRunner.Outcome#describe()} states it, except that a failed top-k
   * expectation gives the rank of its text among the results instead of quoting every result: the
   * order of the other results rests on close scores, which a different model build or vector width
   * may swap.
   */
  static String describe(ScenarioRunner.Outcome outcome) {
    var parts = new ArrayList<String>();
    for (var failed : outcome.failed()) {
      var top = TOP.matcher(failed.statement());
      parts.add(
          failed.kind().equals("top") && top.matches()
              ? failed.statement() + " (" + rankOf(top.group(1), outcome.body()) + ")"
              : failed.describe());
    }
    return (outcome.status() < 0 ? "no response" : "status " + outcome.status())
        + ": "
        + String.join("; ", parts);
  }

  /** Where {@code text} is among the response's {@code data} results, as the record states it. */
  private static String rankOf(String text, String body) {
    JsonNode results;
    try {
      results = ServerClient.JSON.readTree(body).path("data");
    } catch (IOException e) {
      return "response not JSON";
    }
    for (var i = 0; i < results.size(); i++) {
      var hit = results.get(i);
      if (hit.path("text").asText(hit.path("content").asText("")).contains(text)) {
        return "at rank " + (i + 1) + " of " + results.size() + " returned";
      }
    }
    return "not among the " + results.size() + " returned";
  }

  /**
   * A broken run's outcome as committed: deterministic (record ids masked as {@code <id>}; no ports
   * or times), and quoting the failed expectations as the runner stated them, a top-k expectation
   * with its text's rank ({@link #describe}); nothing of a response body is quoted.
   */
  static String record(
      String file,
      Scenario scenario,
      String fault,
      String description,
      int controlForwarded,
      ScenarioRunner.StepFailure failure,
      ExpectedFailure judged) {
    var step = scenario.steps().get(failure.step() - 1);
    var out = new StringBuilder();
    out.append(
        "# memory-e2e broken-server record (#186). Written by BrokenStoriesTest; do not edit.\n");
    out.append("scenario: ").append(file).append(" (").append(scenario.name()).append(")\n");
    out.append("story: ").append(scenario.story()).append('\n');
    out.append("fault: ").append(fault).append(" - ").append(description).append('\n');
    out.append("control (no fault, pass-through proxy, its own server): passed, ")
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
      out.append("  failed: ")
          .append(ID.matcher(describe(outcome)).replaceAll("<id>"))
          .append('\n');
    }
    out.append("  judged as: ")
        .append(judged.issue())
        .append(" at step ")
        .append(judged.step())
        .append(", ")
        .append(judged.expectation())
        .append('\n');
    return out.toString();
  }
}
