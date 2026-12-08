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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine.Help.Ansi;

/**
 * #625: the CLI writes colour only to a terminal, and never when {@code NO_COLOR} is set. The
 * redirected cases run the real entry point in a child JVM whose stdout is a pipe, so the console
 * the CLI sees is the operating system's.
 */
class ColourOutputTest {

  private static final String ESC = "\u001b";

  @TempDir Path home;

  /**
   * Under Git Bash on Windows picocli's {@code Ansi.AUTO} counts {@code OSTYPE} or an xterm {@code
   * TERM} as a terminal even when stdout is a file. {@code CLICOLOR_FORCE} makes the same
   * misjudgement on every operating system, so this fails without the fix wherever it runs.
   */
  @Test
  void helpWrittenToAPipeCarriesNoEscapes() throws Exception {
    var out =
        launch(Map.of("OSTYPE", "msys", "TERM", "xterm-256color", "CLICOLOR_FORCE", "1"), "--help");

    assertThat(out).startsWith("Usage: memory ").doesNotContain(ESC);
  }

  @Test
  void subcommandHelpWrittenToAPipeCarriesNoEscapes() throws Exception {
    var out = launch(Map.of("CLICOLOR_FORCE", "1"), "recall", "--help");

    assertThat(out).startsWith("Usage: memory recall ").doesNotContain(ESC);
  }

  @Test
  void noColorWrittenToAPipeCarriesNoEscapes() throws Exception {
    var out = launch(Map.of("NO_COLOR", "1", "TERM", "xterm-256color"), "--help");

    assertThat(out).startsWith("Usage: memory ").doesNotContain(ESC);
  }

  /** The decision itself, for the terminal case a pipe cannot reach. */
  @Test
  void colourIsOffWithoutATerminalOrWithNoColorAndLeftToTheTerminalOtherwise() {
    assertThat(MemoryCli.ansi(Map.of(), false)).isEqualTo(Ansi.OFF);
    assertThat(MemoryCli.ansi(Map.of("NO_COLOR", "1"), true)).isEqualTo(Ansi.OFF);
    // no-color.org: any value, so an empty one counts too.
    assertThat(MemoryCli.ansi(Map.of("NO_COLOR", ""), true)).isEqualTo(Ansi.OFF);
    assertThat(MemoryCli.ansi(Map.of("TERM", "xterm-256color"), true)).isEqualTo(Ansi.AUTO);
  }

  /**
   * A real pseudo-terminal from {@code script(1)}: help keeps its colour, and {@code NO_COLOR}
   * still removes it. Skipped where {@code script} is not available (Windows).
   */
  @Test
  void aTerminalKeepsColourUnlessNoColorIsSet() throws Exception {
    var script = Path.of("/usr/bin/script");
    assumeTrue(Files.isExecutable(script), "script(1) provides a pseudo-terminal");

    var coloured = launchInTerminal(Map.of("TERM", "xterm-256color"), "--help");
    assertThat(coloured).contains("Usage:").contains(ESC + "[");

    var plain = launchInTerminal(Map.of("TERM", "xterm-256color", "NO_COLOR", "1"), "--help");
    assertThat(plain).contains("Usage:").doesNotContain(ESC + "[");
  }

  private List<String> javaCommand(String... args) {
    var command = new ArrayList<String>();
    command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
    command.addAll(List.of("-cp", System.getProperty("java.class.path")));
    command.add(MemoryCliMain.class.getName());
    command.addAll(List.of(args));
    return command;
  }

  private String launch(Map<String, String> variables, String... args) throws Exception {
    return run(javaCommand(args), variables);
  }

  private String launchInTerminal(Map<String, String> variables, String... args) throws Exception {
    var java = javaCommand(args);
    var command = new ArrayList<String>();
    command.add("/usr/bin/script");
    command.add("-q");
    if (System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("mac")) {
      command.add("/dev/null");
      command.addAll(java);
    } else {
      command.add("-e");
      command.add("-c");
      command.add(String.join(" ", java.stream().map(ColourOutputTest::shellQuote).toList()));
      command.add("/dev/null");
    }
    return run(command, variables);
  }

  private static String shellQuote(String word) {
    return "'" + word.replace("'", "'\\''") + "'";
  }

  private String run(List<String> command, Map<String, String> variables) throws Exception {
    var builder = new ProcessBuilder(command);
    var environment = builder.environment();
    environment
        .keySet()
        .removeIf(
            key ->
                key.startsWith("MEMORY_")
                    || key.startsWith("CLICOLOR")
                    || key.equals("NO_COLOR")
                    || key.equals("OSTYPE")
                    || key.equals("TERM"));
    environment.put("MEMORY_HOME", home.toString());
    environment.putAll(variables);
    var process = builder.start();
    process.getOutputStream().close();
    var err = CompletableFuture.supplyAsync(() -> readAll(process.getErrorStream()));
    var out = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    assertThat(process.waitFor(60, TimeUnit.SECONDS)).isTrue();
    assertThat(process.exitValue()).as(err.get()).isZero();
    return out;
  }

  private static String readAll(java.io.InputStream stream) {
    try {
      return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
    } catch (java.io.IOException e) {
      throw new java.io.UncheckedIOException(e);
    }
  }
}
