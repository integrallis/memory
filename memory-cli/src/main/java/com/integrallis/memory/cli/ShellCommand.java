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
 * the same store exits busy (7) until the shell exits; the embedder is loaded once, on first use.
 *
 * <p>Each line takes the shell's global options as its defaults (see {@link HeldBackend}), is split
 * into words by {@link #split(String)}, and is then parsed by the same picocli parser as a
 * single-shot command, so nothing drifts. Splitting follows the POSIX shell's quoting: whitespace
 * separates words; inside single quotes nothing is special; inside double quotes a backslash
 * escapes only {@code "} and itself; elsewhere a backslash escapes the next character, so a Windows
 * path is quoted or written with doubled backslashes. An empty quoted word ({@code ""}) is an
 * argument. A line with an unclosed quote, or ending in a backslash, is a usage error and is not
 * run.
 *
 * <p>The shell exits 0 when every line it ran succeeded; otherwise it reports how many failed and
 * exits with the last failure's code, so a refused or mistyped line is not hidden from a script
 * that pipes lines into it. Tab completes command names, options and option values from that
 * parser. History is kept in {@code $MEMORY_HOME/shell-history}. The REPL loops until {@code exit},
 * {@code quit} or end of input ({@code Ctrl-D}); {@code Ctrl-C} discards the line being typed.
 */
@Command(
    name = "shell",
    mixinStandardHelpOptions = true,
    versionProvider = MemoryCli.Version.class,
    description = {
      "Start an interactive shell with the backend kept open.",
      "Commands are the same as the single-shot CLI, and take the shell's global options as"
          + " their defaults. Type 'exit' or 'quit' to leave.",
      "Words are split as a POSIX shell splits them: quotes group words and a backslash escapes"
          + " the next character, so quote a Windows path or double its backslashes.",
      "Exits 0 when every line succeeded, else with the last failing line's code."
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
      var held = Optional.of(new HeldBackend(backend, settings, invocation.flags()));
      var reader =
          LineReaderBuilder.builder()
              .terminal(terminal)
              // Set before the history attaches, so attaching loads the earlier sessions' lines.
              .variable(LineReader.HISTORY_FILE, historyFile)
              .history(new DefaultHistory())
              .completer(new Completion(env))
              // "!" is text in a memory, not a history event to expand.
              .option(LineReader.Option.DISABLE_EVENT_EXPANSION, true)
              .build();

      var failed = 0;
      var lastFailure = ExitCode.OK.code();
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

        List<String> words;
        try {
          words = split(line);
        } catch (CliException unparsable) {
          CliDocument.writeError(
              ExitCode.USAGE,
              unparsable.getMessage() + "; the line was not run",
              invocation.outputFormatOrHuman(),
              env.err());
          failed++;
          lastFailure = ExitCode.USAGE.code();
          continue;
        }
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
        if (exitCode != ExitCode.OK.code()) {
          failed++;
          lastFailure = exitCode;
        }
      }

      reader.getHistory().save();
      if (failed > 0) {
        throw new CliException(
            exitCode(lastFailure),
            failed
                + (failed == 1 ? " line" : " lines")
                + " in the shell failed; the last exited "
                + lastFailure);
      }
    } catch (IOException e) {
      throw new CliException(ExitCode.ERROR, "terminal error: " + e.getMessage());
    }

    var fields = new LinkedHashMap<String, Object>();
    fields.put("exited", true);
    return CliDocument.of("shell", fields, "goodbye");
  }

  /**
   * Splits a line into words as a POSIX shell does (see the class description).
   *
   * @param line the line as typed
   * @return its words; a blank line has none
   * @throws CliException usage when a quote is not closed or the line ends in a backslash
   */
  static List<String> split(String line) {
    var words = new ArrayList<String>();
    var word = new StringBuilder();
    var inWord = false;
    var i = 0;
    while (i < line.length()) {
      var c = line.charAt(i);
      if (Character.isWhitespace(c)) {
        if (inWord) {
          words.add(word.toString());
          word.setLength(0);
          inWord = false;
        }
        i++;
      } else if (c == '\\') {
        if (i + 1 >= line.length()) {
          throw CliException.usage("the line ends in a backslash");
        }
        word.append(line.charAt(i + 1));
        inWord = true;
        i += 2;
      } else if (c == '\'' || c == '"') {
        var close = c == '\'' ? line.indexOf('\'', i + 1) : closingDoubleQuote(line, i + 1);
        if (close < 0) {
          throw CliException.usage("missing closing quote (" + c + ")");
        }
        for (var j = i + 1; j < close; j++) {
          var q = line.charAt(j);
          // Inside double quotes a backslash escapes only a double quote and itself.
          if (c == '"' && q == '\\' && (line.charAt(j + 1) == '"' || line.charAt(j + 1) == '\\')) {
            j++;
            q = line.charAt(j);
          }
          word.append(q);
        }
        inWord = true;
        i = close + 1;
      } else {
        word.append(c);
        inWord = true;
        i++;
      }
    }
    if (inWord) {
      words.add(word.toString());
    }
    return words;
  }

  /** The index of the double quote closing one opened before {@code from}, or -1. */
  private static int closingDoubleQuote(String line, int from) {
    for (var i = from; i < line.length(); i++) {
      if (line.charAt(i) == '\\') {
        i++;
      } else if (line.charAt(i) == '"') {
        return i;
      }
    }
    return -1;
  }

  /** The exit code with this number. */
  private static ExitCode exitCode(int code) {
    for (var candidate : ExitCode.values()) {
      if (candidate.code() == code) {
        return candidate;
      }
    }
    return ExitCode.ERROR;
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
