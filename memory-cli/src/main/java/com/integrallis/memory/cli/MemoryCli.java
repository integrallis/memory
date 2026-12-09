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

import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Map;
import java.util.Optional;
import picocli.CommandLine;

/**
 * The {@code memory} command line, runnable in process: {@link #run} parses, executes and reports,
 * and returns the exit code instead of exiting, so tests and the real entry point share one path.
 *
 * <p>Results go to stdout in the chosen format; errors go to stderr, as JSON when the format is
 * machine-readable, and every failure ends with a documented {@link ExitCode}.
 */
public final class MemoryCli {

  /** The variable that turns colour off when set to any value (no-color.org). */
  static final String NO_COLOR = "NO_COLOR";

  private MemoryCli() {}

  /**
   * Runs one command line.
   *
   * @param env the process environment and streams
   * @param args the arguments
   * @return the exit code
   */
  public static int run(CliEnvironment env, String... args) {
    return run(env, Optional.empty(), args);
  }

  /**
   * Runs one command line inside {@code memory shell}, on the backend the shell holds open (#402).
   *
   * @param env the process environment and streams
   * @param held the shell's backend, or empty for a single-shot command
   * @param args the arguments
   * @return the exit code
   */
  static int run(CliEnvironment env, Optional<HeldBackend> held, String... args) {
    var line = commandLine(env, held);
    var root = (MemoryCommand) line.getCommandSpec().userObject();
    line.setParameterExceptionHandler(
        (invalid, arguments) -> {
          var format = root.invocation().outputFormatOrHuman();
          CliDocument.writeError(ExitCode.USAGE, invalid.getMessage(), format, env.err());
          if (!format.machineReadable()) {
            env.err()
                .println(
                    "Try '"
                        + invalid.getCommandLine().getCommandSpec().qualifiedName(" ")
                        + " --help' for usage.");
          }
          return ExitCode.USAGE.code();
        });
    line.setExecutionExceptionHandler(
        (failure, failedLine, parsed) -> {
          var code = ExitCode.of(failure);
          var message =
              failure.getMessage() == null
                  ? failure.getClass().getSimpleName()
                  : failure.getMessage();
          CliDocument.writeError(code, message, root.invocation().outputFormatOrHuman(), env.err());
          return code.code();
        });
    var exit = line.execute(args);
    env.out().flush();
    env.err().flush();
    return exit;
  }

  /**
   * The parser, with every command registered and its streams pointed at {@code env}'s. The schema,
   * the completion script and the help text are all generated from this.
   *
   * @param env the process environment and streams
   * @return the command line
   */
  public static CommandLine commandLine(CliEnvironment env) {
    return commandLine(env, Optional.empty());
  }

  private static CommandLine commandLine(CliEnvironment env, Optional<HeldBackend> held) {
    var line = new CommandLine(new MemoryCommand(env, held));
    line.setOut(new PrintWriter(env.out(), true, StandardCharsets.UTF_8));
    line.setErr(new PrintWriter(env.err(), true, StandardCharsets.UTF_8));
    line.setColorScheme(CommandLine.Help.defaultColorScheme(ansi(env.variables(), terminal())));
    var footer = new ArrayList<String>();
    footer.add("%nExit codes:");
    for (var code : ExitCode.values()) {
      footer.add("  " + code.code() + "  " + code.meaning());
    }
    line.getCommandSpec().usageMessage().footer(footer.toArray(String[]::new));
    return line;
  }

  /**
   * Whether help and usage text carry colour (#625): never without a terminal, never when {@code
   * NO_COLOR} is set to any value (no-color.org), and otherwise as picocli decides for the
   * terminal. Picocli's own {@code AUTO} counts a Git Bash or MSYS shell as a terminal even when
   * stdout is a file, so the console check is made here.
   *
   * @param variables the environment variables
   * @param terminal whether the process has an interactive terminal
   * @return the colour mode
   */
  static CommandLine.Help.Ansi ansi(Map<String, String> variables, boolean terminal) {
    if (!terminal || variables.containsKey(NO_COLOR)) {
      return CommandLine.Help.Ansi.OFF;
    }
    return CommandLine.Help.Ansi.AUTO;
  }

  /**
   * Whether stdout is an interactive terminal: a console that is one, not a redirect. {@code
   * isTerminal()} is the test, since JDK 22's console can exist with stdout redirected.
   */
  private static boolean terminal() {
    var console = System.console();
    return console != null && console.isTerminal();
  }

  /**
   * The colours for text written to stderr, decided from stderr itself (review of #665): bare
   * {@code memory} writes its usage there, and stdout being a terminal says nothing about stderr.
   *
   * @param env the process environment, for {@code NO_COLOR}
   * @return the colour scheme for stderr
   */
  static CommandLine.Help.ColorScheme stderrColours(CliEnvironment env) {
    return CommandLine.Help.defaultColorScheme(ansi(env.variables(), stderrTerminal()));
  }

  /**
   * Whether stderr is a terminal, by JLine's exec provider (already the shell's): {@code test -t 2}
   * on a POSIX system, the stream's pty name under Cygwin or MSYS. Asked only when something is
   * about to be written there; a failure to tell counts as no terminal.
   */
  private static boolean stderrTerminal() {
    try {
      return new org.jline.terminal.impl.exec.ExecTerminalProvider()
          .isSystemStream(org.jline.terminal.spi.SystemStream.Error);
    } catch (RuntimeException unknown) {
      return false;
    }
  }

  /**
   * This build's version: the jar's implementation version, or {@code dev} when run from classes.
   */
  public static String version() {
    return Optional.ofNullable(MemoryCli.class.getPackage().getImplementationVersion())
        .orElse("dev");
  }

  /** Supplies {@code --version}. */
  static final class Version implements CommandLine.IVersionProvider {
    @Override
    public String[] getVersion() {
      return new String[] {"memory " + version()};
    }
  }
}
