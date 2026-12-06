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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.jline.reader.Candidate;
import org.jline.reader.Completer;
import org.jline.reader.EndOfFileException;
import org.jline.reader.LineReader;
import org.jline.reader.LineReaderBuilder;
import org.jline.reader.ParsedLine;
import org.jline.reader.UserInterruptException;
import org.jline.reader.impl.history.DefaultHistory;
import org.jline.terminal.TerminalBuilder;
import picocli.AutoComplete;
import picocli.CommandLine.Command;

/**
 * {@code memory shell}: an interactive REPL that keeps the backend open. JLine 3 provides history,
 * tab-completion and line editing (#402).
 *
 * <p>The shell opens the backend its settings select once, when it starts, and every command it
 * runs uses that backend; it closes it on exit. Embedded, that means the store directory is created
 * if missing and the store lock is held for the whole session, so another {@code memory} process on
 * the same store exits busy (5) until the shell exits; the embedder is loaded once, on first use.
 *
 * <p>Each line is split into words by JLine's parser, which honours single and double quotes and
 * backslash escapes, and is then parsed by the same picocli parser as a single-shot command, so
 * nothing drifts. Tab completes command names, options and option values from that parser. History
 * is kept in {@code $MEMORY_HOME/shell-history}. The REPL loops until {@code exit}, {@code quit} or
 * end of input ({@code Ctrl-D}); {@code Ctrl-C} discards the line being typed.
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

  /** The words the shell answers itself, rather than the parser. */
  private static final List<String> BUILT_INS = List.of("exit", "quit", "help");

  @Override
  CliDocument execute(Invocation invocation) {
    if (invocation.inShell()) {
      throw CliException.usage("already in the shell");
    }
    var env = invocation.env();
    var historyFile = env.home().resolve("shell-history");
    var prompt = buildPrompt(invocation);
    var settings = invocation.settings();

    try (var backend = Backend.open(invocation);
        var terminal = TerminalBuilder.builder().system(true).dumb(true).build()) {
      if (backend instanceof EmbeddedBackend embedded) {
        embedded.openForSession();
      }
      var held =
          Optional.of(new HeldBackend(backend, settings, invocation.flags().insecureToken()));
      var reader =
          LineReaderBuilder.builder()
              .terminal(terminal)
              // Set before the history attaches, so attaching loads the earlier sessions' lines.
              .variable(LineReader.HISTORY_FILE, historyFile)
              .history(new DefaultHistory())
              .completer(new Completion(env))
              .build();

      while (true) {
        String line;
        try {
          line = reader.readLine(prompt);
        } catch (UserInterruptException e) {
          // Ctrl-C: discard the line, return to the prompt.
          env.out().println("^C");
          continue;
        } catch (EndOfFileException e) {
          // Ctrl-D: exit gracefully.
          break;
        }

        var words = words(reader.getParsedLine());
        if (words.isEmpty()) {
          continue;
        }
        var first = words.getFirst();
        if (words.size() == 1 && (first.equals("exit") || first.equals("quit"))) {
          break;
        }
        if (words.size() == 1 && first.equals("help")) {
          printHelp(env);
          continue;
        }
        var exitCode = MemoryCli.run(env, held, words.toArray(String[]::new));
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

  /** The words of an accepted line, quotes removed; a blank line has none. */
  private static List<String> words(ParsedLine parsed) {
    var words = new ArrayList<String>();
    if (parsed != null) {
      for (var word : parsed.words()) {
        if (!word.isEmpty()) {
          words.add(word);
        }
      }
    }
    return words;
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

  /** Prints the commands, read from the parser, and the shell's own words. */
  private static void printHelp(CliEnvironment env) {
    var commands =
        MemoryCli.commandLine(env).getCommandSpec().subcommands().keySet().stream()
            .filter(name -> !name.equals("shell"))
            .toList();
    env.out().println("Commands: " + String.join(", ", commands));
    env.out().println("Special:  " + String.join(", ", BUILT_INS));
    env.out().println("Type a command with --help for its options.");
  }

  /**
   * Tab completion from the CLI's own parser: command and subcommand names, each command's options,
   * and an option's declared values (picocli's {@link AutoComplete#complete}, the method the
   * generated bash completion script is built from). The shell's own words complete first.
   */
  static final class Completion implements Completer {

    private final CliEnvironment env;

    Completion(CliEnvironment env) {
      this.env = Objects.requireNonNull(env, "env");
    }

    @Override
    public void complete(LineReader reader, ParsedLine line, List<Candidate> candidates) {
      if (line.wordIndex() == 0) {
        BUILT_INS.forEach(word -> candidates.add(new Candidate(word)));
      }
      // A parser of its own: completing parses the words typed so far into its command objects.
      var spec = MemoryCli.commandLine(env).getCommandSpec();
      var found = new ArrayList<CharSequence>();
      AutoComplete.complete(
          spec, line.words().toArray(String[]::new), line.wordIndex(), 0, line.cursor(), found);
      found.forEach(candidate -> candidates.add(new Candidate(candidate.toString())));
    }
  }
}
