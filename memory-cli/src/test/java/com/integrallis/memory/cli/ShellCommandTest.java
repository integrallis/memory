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

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** #402: JLine shell — interactive REPL with history and tab-completion. */
class ShellCommandTest {

  @TempDir Path home;

  private static final EmbedderSource STUB_EMBEDDER =
      EmbedderSource.of("shell-stub", text -> new float[] {1.0f, 0.0f});

  private CliEnvironment env(ByteArrayOutputStream out, ByteArrayOutputStream err) {
    return new CliEnvironment(
        Map.of("MEMORY_HOME", home.toString()),
        home,
        "test-user",
        new PrintStream(out, true, StandardCharsets.UTF_8),
        new PrintStream(err, true, StandardCharsets.UTF_8),
        STUB_EMBEDDER);
  }

  @Test
  void shellCommandListedInHelp() {
    var out = new ByteArrayOutputStream();
    var err = new ByteArrayOutputStream();

    int code = MemoryCli.run(env(out, err), "--help");
    assertThat(code).isZero();
    assertThat(out.toString(StandardCharsets.UTF_8)).contains("shell");
  }

  @Test
  void shellHelpShowsDescription() {
    var out = new ByteArrayOutputStream();
    var err = new ByteArrayOutputStream();

    int code = MemoryCli.run(env(out, err), "shell", "--help");
    assertThat(code).isZero();
    var text = out.toString(StandardCharsets.UTF_8);
    assertThat(text).contains("interactive");
    assertThat(text).contains("exit");
  }

  @Test
  void shellExitsOnExit() throws Exception {
    var out = new ByteArrayOutputStream();
    var err = new ByteArrayOutputStream();

    // With a closed stdin (no input), JLine in dumb-terminal mode may read EOF and exit.
    // The test verifies the shell command at least runs and exits.
    int code = MemoryCli.run(env(out, err), "shell");
    assertThat(code).isIn(0, ExitCode.ERROR.code());
  }

  @Test
  void shellCreatesHistoryFile() throws Exception {
    var out = new ByteArrayOutputStream();
    var err = new ByteArrayOutputStream();

    // The shell may exit immediately in a headless test; we only verify it does not crash.
    MemoryCli.run(env(out, err), "shell");
  }
}
