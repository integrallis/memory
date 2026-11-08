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
package com.integrallis.memory.cli;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * #292 from the command line, embedded: {@code memory task begin}, {@code note} and {@code end},
 * each its own invocation, so the task lives in the store's session log between them, as it would
 * between the steps of a hook script. Parity with a server is {@code CliParityTest}.
 */
class TaskCommandTest {

  @TempDir Path home;

  private CliRun memory(Map<String, String> env, String... args) {
    var all = new ArrayList<String>(List.of("--store", home.resolve("store").toString()));
    all.addAll(List.of(args));
    return CliRun.in(home, env, all.toArray(String[]::new));
  }

  private CliRun memory(String... args) {
    return memory(Map.of(), args);
  }

  private String begin(String... extra) {
    var args = new ArrayList<String>(List.of("task", "begin"));
    args.addAll(List.of(extra));
    args.addAll(List.of("-o", "json"));
    var run = memory(args.toArray(String[]::new));
    assertThat(run.exit()).as(run.err()).isZero();
    assertThat(run.json().get("kind").asString()).isEqualTo("task-begun");
    return run.json().get("task").get("id").asString();
  }

  private CliRun note(String task, String text) {
    return memory("task", "note", task, text, "-o", "json");
  }

  @Test
  void aFailedTaskWritesNothingAndTheJournalSaysWhy() throws Exception {
    var task = begin();
    var noted = note(task, "The VPN needs MFA.");
    assertThat(noted.exit()).as(noted.err()).isZero();
    assertThat(noted.json().get("staged").asInt()).isEqualTo(1);

    var ended =
        memory("task", "end", task, "--outcome", "failed", "--reason", "tests red", "-o", "json");

    assertThat(ended.exit()).as(ended.err()).isZero();
    var result = ended.json().get("result");
    assertThat(result.get("settlement").asString()).isEqualTo("DISCARDED");
    assertThat(result.get("discarded").asInt()).isEqualTo(1);
    assertThat(memory("list", "--all", "-o", "json").json().get("items").size()).isZero();
    // Read from the store's journal file, which is what the store wrote; `memory log` reading the
    // same lines is logListsAFailedTasksLinesToTheUserAndItsAgentOnly (#307).
    var outcomes = new ArrayList<String>();
    for (var line :
        java.nio.file.Files.readAllLines(
            home.resolve("store").resolve(EmbeddedBackend.JOURNAL_FILE))) {
      outcomes.add(
          com.integrallis.memory.api.admission.AdmissionJournal.Entry.parse(line).outcome().name());
    }
    assertThat(outcomes).containsExactly("RETIRED", "TASK_SETTLED");
  }

  /**
   * #307: {@code memory log} lists a failed task's discarded note and its {@code TASK_SETTLED} line
   * to the user and to the agent that ran the task, and neither to another agent while agent
   * memories are private.
   */
  @Test
  void logListsAFailedTasksLinesToTheUserAndItsAgentOnly() {
    var isolated = Map.of("MEMORY_ISOLATION_AGENT_PRIVATE", "true");
    var begun = memory(isolated, "--agent", "planner", "task", "begin", "-o", "json");
    assertThat(begun.exit()).as(begun.err()).isZero();
    var task = begun.json().get("task").get("id").asString();
    var noted =
        memory(isolated, "--agent", "planner", "task", "note", task, "Vault key.", "-o", "json");
    assertThat(noted.exit()).as(noted.err()).isZero();
    var ended =
        memory(
            isolated,
            "--agent",
            "planner",
            "task",
            "end",
            task,
            "--outcome",
            "failed",
            "-o",
            "json");
    assertThat(ended.exit()).as(ended.err()).isZero();

    assertThat(logOutcomes(isolated)).containsExactly("RETIRED", "TASK_SETTLED");
    assertThat(logOutcomes(isolated, "--agent", "planner"))
        .containsExactly("RETIRED", "TASK_SETTLED");
    assertThat(logOutcomes(isolated, "--agent", "coder")).isEmpty();
  }

  private List<String> logOutcomes(Map<String, String> env, String... principal) {
    var args = new ArrayList<String>(List.of(principal));
    args.addAll(List.of("log", "-o", "json"));
    var run = memory(env, args.toArray(String[]::new));
    assertThat(run.exit()).as(run.err()).isZero();
    var outcomes = new ArrayList<String>();
    run.json().get("items").forEach(item -> outcomes.add(item.get("outcome").asString()));
    return outcomes;
  }

  @Test
  void aSuccessReportedByAHookIsPromotedAndCarriesItsAuthority() {
    var task = begin();
    note(task, "Integration tests need Docker.");

    var ended =
        memory(
            "task",
            "end",
            task,
            "--outcome",
            "succeeded",
            "--authority",
            "HOOK",
            "--command",
            "./gradlew test",
            "--exit-code",
            "0",
            "-o",
            "json");

    assertThat(ended.exit()).as(ended.err()).isZero();
    assertThat(ended.json().get("result").get("promoted").asInt()).isEqualTo(1);
    var listed = memory("list", "-o", "json").json().get("items");
    assertThat(listed.size()).isEqualTo(1);
    assertThat(listed.get(0).get("authority").asString()).isEqualTo("HOOK");
  }

  @Test
  void aSuccessWithoutAnAuthorityIsAUsageError() {
    var task = begin();
    var run = memory("task", "end", task, "--outcome", "succeeded", "-o", "json");
    assertThat(run.exit()).isEqualTo(ExitCode.USAGE.code());
    assertThat(run.err()).contains("--authority");
    // Nothing was settled: the task is still open.
    assertThat(note(task, "Still open.").exit()).isZero();
  }

  @Test
  void anUnknownTaskIsNotFoundAndAnUnknownOutcomeIsAUsageError() {
    assertThat(note("task-missing", "x").exit()).isEqualTo(ExitCode.NOT_FOUND.code());
    var task = begin();
    assertThat(memory("task", "end", task, "--outcome", "passed", "-o", "json").exit())
        .isEqualTo(ExitCode.USAGE.code());
  }

  @Test
  void aChildJoinsItsParentAndTheContextIsRecalledAtBegin() {
    memory("remember", "Deploys go through Argo.", "-o", "json");
    var begun =
        memory("task", "begin", "--context", "deploys Argo", "--context-limit", "2", "-o", "json");
    assertThat(begun.json().get("task").get("context").get(0).get("content").asString())
        .isEqualTo("Deploys go through Argo.");
    var parent = begun.json().get("task").get("id").asString();

    var child = begin("--parent", parent);
    note(child, "Argo syncs every three minutes.");
    var merged =
        memory(
            "task", "end", child, "--outcome", "succeeded", "--authority", "AGENT", "-o", "json");
    assertThat(merged.json().get("result").get("settlement").asString())
        .isEqualTo("MERGED_INTO_PARENT");

    var ended = memory("task", "end", parent, "-o", "json");
    assertThat(ended.json().get("result").get("staged").asInt()).isEqualTo(1);
    assertThat(ended.json().get("result").get("outcome").asString()).isEqualTo("ABANDONED");
  }

  @Test
  void anotherAgentsTaskIsRefusedUnderAgentPrivacy() {
    var privacy = Map.of("MEMORY_ISOLATION_AGENT_PRIVATE", "true");
    var begun = memory(privacy, "--agent", "planner", "task", "begin", "-o", "json");
    var task = begun.json().get("task").get("id").asString();

    var refused = memory(privacy, "--agent", "coder", "task", "note", task, "x", "-o", "json");

    assertThat(refused.exit()).isEqualTo(ExitCode.REFUSED.code());
    assertThat(memory(privacy, "--agent", "planner", "task", "note", task, "y").exit()).isZero();
  }

  @Test
  void theOutcomeGateIsReportedAndAppliedFromTheEnvironment() {
    var gate = Map.of("MEMORY_TASKS_OUTCOME_GATE", "true");
    assertThat(memory(gate, "config", "-o", "json").out()).contains("\"taskOutcomeGate\"");
    var task = memory(gate, "task", "begin", "-o", "json").json().get("task").get("id").asString();
    memory(gate, "task", "note", task, "Self-certified.");

    var ended =
        memory(
            gate,
            "task",
            "end",
            task,
            "--outcome",
            "succeeded",
            "--authority",
            "AGENT",
            "-o",
            "json");

    assertThat(ended.json().get("result").get("gateRefused").asBoolean()).isTrue();
    assertThat(memory("list", "--all", "-o", "json").json().get("items").size()).isZero();
  }
}
