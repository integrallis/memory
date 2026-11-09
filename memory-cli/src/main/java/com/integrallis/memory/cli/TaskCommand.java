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

import java.time.Instant;
import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.Callable;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;
import picocli.CommandLine.Spec;

/**
 * {@code memory task}: a coding agent's task scope (#292), for hook scripts. {@code begin} opens a
 * task and prints its id, {@code note} stages what was learned, {@code end} reports the outcome and
 * settles: a success promotes the notes through admission, a failure discards them, journalled.
 * {@code status} reads a task without changing it. Each is one invocation; the task lives in the
 * store (or the server) between them.
 */
@Command(
    name = "task",
    mixinStandardHelpOptions = true,
    versionProvider = MemoryCli.Version.class,
    description = {
      "A coding agent's task: notes staged during it become long-term memory only if it succeeds.",
      "begin prints the task id; note, end and status take it. Notes from a failed task are"
          + " discarded, each journalled."
    },
    subcommands = {
      TaskCommand.Begin.class,
      TaskCommand.Note.class,
      TaskCommand.End.class,
      TaskCommand.Status.class
    })
final class TaskCommand implements Callable<Integer> {

  @Spec CommandSpec spec;

  /** {@code memory task} alone is incomplete. */
  @Override
  public Integer call() {
    throw new CommandLine.ParameterException(
        spec.commandLine(), "a task subcommand is required: begin, note, end or status");
  }

  /** {@code memory task begin}: opens a task, or a child of an open one. */
  @Command(
      name = "begin",
      mixinStandardHelpOptions = true,
      versionProvider = MemoryCli.Version.class,
      description = {
        "Open a task and print its id, with what memory already holds for --context.",
        "With --parent the task is a child: its notes join the parent's on success. A parent that"
            + " is not an open task exits 6."
      })
  static final class Begin extends BackendCommand {

    @Option(
        names = "--context",
        paramLabel = "QUERY",
        description = "Recall memories for QUERY once, now, as the task's context.")
    String context;

    @Option(
        names = "--context-limit",
        paramLabel = "N",
        defaultValue = "10",
        description = "How many memories --context recalls at most (default ${DEFAULT-VALUE}).")
    int contextLimit;

    @Option(
        names = "--parent",
        paramLabel = "TASK",
        description = "Open the task as a child of the open task TASK.")
    String parent;

    @Option(
        names = "--on-unsettled",
        paramLabel = "RULE",
        completionCandidates = Rules.class,
        description =
            "What `task end` with no --outcome does with the notes: ${COMPLETION-CANDIDATES}"
                + " (default discard).")
    String onUnsettled;

    @Override
    CliDocument run(Backend backend) {
      if (contextLimit < 1) {
        throw CliException.usage("--context-limit must be positive, not " + contextLimit);
      }
      var rule = Optional.ofNullable(onUnsettled).map(Begin::rule);
      var begun =
          backend.beginTask(
              new Backend.TaskBegin(
                  Optional.ofNullable(parent),
                  Optional.ofNullable(context).filter(query -> !query.isBlank()),
                  contextLimit,
                  rule));
      var now = Instant.now();
      var task = new LinkedHashMap<String, Object>();
      task.put("id", begun.id());
      task.put("parentId", begun.parent().orElse(null));
      task.put("context", begun.context().stream().map(record -> record.fields(now)).toList());
      var fields = new LinkedHashMap<String, Object>();
      fields.put("task", task);
      var human = new StringBuilder(begun.id());
      for (var record : begun.context()) {
        human.append('\n').append("  ").append(record.line(now));
      }
      return CliDocument.of("task-begun", fields, human.toString());
    }

    private static String rule(String value) {
      var named = value.strip().toLowerCase(Locale.ROOT);
      if (!named.equals("discard") && !named.equals("promote")) {
        throw CliException.usage("--on-unsettled must be discard or promote, not '" + value + "'");
      }
      return named.toUpperCase(Locale.ROOT);
    }
  }

  /** {@code memory task note TASK TEXT}: stages a note in an open task. */
  @Command(
      name = "note",
      mixinStandardHelpOptions = true,
      versionProvider = MemoryCli.Version.class,
      description = {
        "Stage a note in an open task. It is not long-term memory until the task succeeds.",
        "A task that is not open exits 6."
      })
  static final class Note extends BackendCommand {

    @Parameters(index = "0", paramLabel = "TASK", description = "The task, from `task begin`.")
    String task;

    @Parameters(index = "1", paramLabel = "TEXT", description = "What was learned.")
    String text;

    @Option(
        names = {"-t", "--type"},
        paramLabel = "TYPE",
        defaultValue = "semantic",
        description = "The note's memory type (default ${DEFAULT-VALUE}).")
    String type;

    @Override
    CliDocument run(Backend backend) {
      var noted = backend.noteTask(task, text, type);
      var taskFields = new LinkedHashMap<String, Object>();
      taskFields.put("id", noted.taskId());
      var fields = new LinkedHashMap<String, Object>();
      fields.put("task", taskFields);
      fields.put("noteId", noted.noteId());
      fields.put("staged", noted.staged());
      return CliDocument.of(
          "task-noted",
          fields,
          "STAGED  " + noted.noteId() + "  (" + noted.staged() + " staged in " + task + ")");
    }
  }

  /** {@code memory task end TASK}: reports the outcome and settles the task. */
  @Command(
      name = "end",
      mixinStandardHelpOptions = true,
      versionProvider = MemoryCli.Version.class,
      description = {
        "Report a task's outcome and settle it: succeeded promotes its notes through admission"
            + " under --authority, failed discards them, and no --outcome applies the task's"
            + " --on-unsettled rule.",
        "--command, --exit-code and --report-hash are recorded in the journal as declared; they"
            + " are not re-run. A task that is not open exits 6."
      })
  static final class End extends BackendCommand {

    @Parameters(index = "0", paramLabel = "TASK", description = "The task, from `task begin`.")
    String task;

    @Option(
        names = "--outcome",
        paramLabel = "OUTCOME",
        completionCandidates = Outcomes.class,
        description = "How the task ended: ${COMPLETION-CANDIDATES}.")
    String outcome;

    @Option(
        names = "--reason",
        paramLabel = "TEXT",
        description = "Why it failed; recorded with each discarded note.")
    String reason;

    @Option(
        names = "--authority",
        paramLabel = "AUTHORITY",
        completionCandidates = BackendCommand.Authorities.class,
        description =
            "Who reported a success, required with --outcome succeeded: HOOK or VERIFIER for a"
                + " check that ran, AGENT for the agent's own word.")
    String authority;

    @Option(
        names = "--command",
        paramLabel = "COMMAND",
        description = "The check that was run, such as the test command.")
    String command;

    @Option(names = "--exit-code", paramLabel = "N", description = "That check's exit code.")
    Integer exitCode;

    @Option(
        names = "--report-hash",
        paramLabel = "HASH",
        description = "A hash of the check's report.")
    String reportHash;

    @Override
    CliDocument run(Backend backend) {
      var named = Optional.ofNullable(outcome).map(value -> value.strip().toLowerCase(Locale.ROOT));
      if (named.isPresent() && !named.get().equals("succeeded") && !named.get().equals("failed")) {
        throw CliException.usage("--outcome must be succeeded or failed, not '" + outcome + "'");
      }
      var succeeded = named.filter("succeeded"::equals).isPresent();
      if (succeeded && authority == null) {
        throw CliException.usage(
            "--outcome succeeded needs --authority: who reported it (HOOK or VERIFIER for a check"
                + " that ran, AGENT for the agent's own word)");
      }
      var ended =
          backend.endTask(
              new Backend.TaskEnd(
                  task,
                  named,
                  Optional.ofNullable(reason),
                  succeeded ? Optional.of(authority(authority)) : Optional.empty(),
                  Optional.ofNullable(command),
                  Optional.ofNullable(exitCode),
                  Optional.ofNullable(reportHash)));
      var fields = new LinkedHashMap<String, Object>();
      fields.put("result", ended.fields());
      return CliDocument.of(
          "task-ended", fields, ended.settlement() + "  " + task + "  " + ended.reason());
    }
  }

  /** {@code memory task status TASK}: a task's state, read without changing it. */
  @Command(
      name = "status",
      mixinStandardHelpOptions = true,
      versionProvider = MemoryCli.Version.class,
      description = {
        "Show a task without changing it: OPEN or SETTLED, how many notes it holds (or held when"
            + " it settled), its children and, once settled, its outcome.",
        "A settled task is shown for 24 hours after it settles. A task that is neither open nor"
            + " settled within that time exits 6."
      })
  static final class Status extends BackendCommand {

    @Parameters(index = "0", paramLabel = "TASK", description = "The task, from `task begin`.")
    String task;

    @Override
    CliDocument run(Backend backend) {
      var status = backend.taskStatus(task);
      var fields = new LinkedHashMap<String, Object>();
      fields.put("task", status.fields());
      var human =
          new StringBuilder(status.state())
              .append("  ")
              .append(status.taskId())
              .append("  ")
              .append(status.staged())
              .append(" staged");
      if (status.outcome() != null) {
        human.append("  ").append(status.outcome());
      }
      if (status.settlement() != null) {
        human.append("  ").append(status.settlement());
      }
      for (var child : status.children()) {
        human.append('\n').append("  child ").append(child.get("taskId"));
        human.append("  ").append(child.get("state"));
        if (child.get("outcome") != null) {
          human.append("  ").append(child.get("outcome"));
        }
      }
      return CliDocument.of("task-status", fields, human.toString());
    }
  }

  /** The unsettled rules, as completion candidates. */
  static final class Rules implements Iterable<String> {
    @Override
    public Iterator<String> iterator() {
      return Arrays.asList("discard", "promote").iterator();
    }
  }

  /** The outcomes {@code task end} takes, as completion candidates. */
  static final class Outcomes implements Iterable<String> {
    @Override
    public Iterator<String> iterator() {
      return Arrays.asList("succeeded", "failed").iterator();
    }
  }
}
