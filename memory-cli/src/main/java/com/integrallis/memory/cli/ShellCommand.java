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

import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import org.jline.reader.Completer;
import org.jline.reader.EndOfFileException;
import org.jline.reader.LineReader;
import org.jline.reader.LineReaderBuilder;
import org.jline.reader.UserInterruptException;
import org.jline.reader.impl.completer.AggregateCompleter;
import org.jline.reader.impl.completer.StringsCompleter;
import org.jline.reader.impl.history.DefaultHistory;
import org.jline.terminal.TerminalBuilder;
import picocli.CommandLine;
import picocli.CommandLine.Command;

/**
 * {@code memory shell}: an interactive REPL that keeps the backend open. JLine 3 provides history,
 * tab-completion, line editing, and syntax highlighting (#402).
 *
 * <p>Commands are the same as the single-shot CLI, parsed by the same picocli parser, so nothing
 * drifts. The REPL loops until the user types {@code exit} or {@code quit}. {@code Ctrl-C} cancels
 * the current command and returns to the prompt.
 */
@Command(
    name = "shell",
    mixinStandardHelpOptions = true,
    versionProvider = MemoryCli.Version.class,
    description = {
      "Start an interactive shell with the backend kept open.",
      "Commands are the same as the single-shot CLI. Type 'exit' or 'quit' to leave."
    })
final class ShellCommand extends SubCommand {

  @Override
  CliDocument execute(Invocation invocation) {
    var env = invocation.env();
    var home = env.home();
    var historyFile = home.resolve("shell-history");
    var prompt = buildPrompt(invocation);

    try (var backend = Backend.open(invocation)) {
      var terminal = TerminalBuilder.builder().system(true).build();

      var reader =
          LineReaderBuilder.builder()
              .terminal(terminal)
              .history(new DefaultHistory())
              .completer(buildCompleter())
              .build();

      // Persist history across restarts.
      reader.setVariable(LineReader.HISTORY_FILE, historyFile.toString());
      if (Files.exists(historyFile)) {
        reader.getHistory().load();
      }

      env.out().println("memory shell — type 'help' for commands, 'exit' to leave.");
      env.out().println("Backend: " + backend.mode() + " at " + backend.location());

      while (true) {
        String line;
        try {
          line = reader.readLine(prompt);
        } catch (UserInterruptException e) {
          // Ctrl-C: cancel current line, return to prompt.
          env.out().println("^C");
          continue;
        } catch (EndOfFileException e) {
          // Ctrl-D: exit gracefully.
          break;
        }

        if (line == null || line.isBlank()) {
          continue;
        }
        var trimmed = line.trim();
        if (trimmed.equals("exit") || trimmed.equals("quit")) {
          break;
        }
        if (trimmed.equals("help")) {
          printHelp(env);
          continue;
        }

        // Run the command through the existing CLI parser.
        var exitCode = runCommand(env, trimmed);
        if (exitCode == ExitCode.BUSY.code()) {
          env.err().println("Store is locked by another process; retry when it finishes.");
        }
      }

      reader.getHistory().save();
    } catch (IOException e) {
      throw new CliException(ExitCode.ERROR, "terminal error: " + e.getMessage());
    }

    var fields = new LinkedHashMap<String, Object>();
    fields.put("exited", true);
    return CliDocument.of("shell", fields, "goodbye");
  }

  /** Builds a prompt like "acme/jordan> ". */
  private static String buildPrompt(Invocation invocation) {
    var settings = invocation.settings();
    var tenant = settings.values().get("tenant");
    var user = settings.values().get("user");
    var agent = settings.values().get("agent");
    var sb = new StringBuilder();
    sb.append(Objects.requireNonNullElse(tenant, "default"));
    sb.append("/").append(Objects.requireNonNullElse(user, "me"));
    if (agent != null && !agent.isBlank()) {
      sb.append("(").append(agent).append(")");
    }
    sb.append("> ");
    return sb.toString();
  }

  /** Builds a tab-completer from the CLI's command names and global options. */
  private static Completer buildCompleter() {
    // Collect all top-level subcommand names.
    var line = MemoryCli.commandLine(CliEnvironment.system());
    var commands = new ArrayList<String>();
    collectCommands(line.getCommandSpec(), "", commands);
    // Also complete global options when at top level.
    var options =
        List.of(
            "--store",
            "--server",
            "--profile",
            "--output",
            "--tenant",
            "--user",
            "--agent",
            "--insecure-token",
            "--help",
            "--version");
    var all = new ArrayList<String>(commands);
    all.addAll(options);
    return new AggregateCompleter(new StringsCompleter(all));
  }

  /** Recursively collects picocli command names. */
  private static void collectCommands(
      CommandLine.Model.CommandSpec spec, String prefix, List<String> out) {
    for (var sub : spec.subcommands().values()) {
      var name = prefix.isEmpty() ? sub.getCommandName() : prefix + " " + sub.getCommandName();
      out.add(name);
      collectCommands(sub.getCommandSpec(), name, out);
    }
  }

  /** Prints a brief help summary. */
  private static void printHelp(CliEnvironment env) {
    env.out().println("Commands: remember, recall, get, list, update, retract,");
    env.out().println("          history, log, blame, task, config, profile,");
    env.out().println("          up, down, schema, completion");
    env.out().println("Special:  exit, quit, help");
  }

  /**
   * Runs one command line through the existing parser, returning its exit code. Errors are written
   * to the environment's stderr so the REPL stays alive.
   */
  private static int runCommand(CliEnvironment env, String line) {
    var args = line.trim().split("\\s+");
    if (args.length == 0 || args[0].isBlank()) {
      return ExitCode.OK.code();
    }
    // Build a command line that shares the same root as the main CLI but does not exit.
    var fullArgs = new ArrayList<String>();
    fullArgs.addAll(List.of(args));
    return MemoryCli.run(env, fullArgs.toArray(new String[0]));
  }
}
