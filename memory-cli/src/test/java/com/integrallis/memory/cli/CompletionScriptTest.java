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
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The generated scripts load in the shells they are for and register a completion for {@code
 * memory}. Each case runs only where its shell is installed: CI images carry bash, not always zsh.
 */
class CompletionScriptTest {

  @TempDir Path home;

  private record Shell(int status, String out) {}

  private static Shell shell(String... command) throws Exception {
    var process = new ProcessBuilder(command).redirectErrorStream(true).start();
    process.getOutputStream().close();
    var out = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    assertThat(process.waitFor(60, TimeUnit.SECONDS)).isTrue();
    return new Shell(process.exitValue(), out);
  }

  private Path script(String shell) throws Exception {
    var run = CliRun.in(home, "completion", shell);
    assertThat(run.exit()).isZero();
    var file = home.resolve("memory." + shell);
    Files.writeString(file, run.out());
    return file;
  }

  @Test
  void bashRegistersACompletionFunctionForMemory() throws Exception {
    assumeTrue(Files.isExecutable(Path.of("/bin/bash")), "bash is not installed");
    var file = script("bash");

    var loaded = shell("/bin/bash", "-c", "source '" + file + "' && complete -p memory");
    assertThat(loaded.status()).as(loaded.out()).isZero();
    assertThat(loaded.out()).contains("memory");
  }

  @Test
  void zshRegistersACompletionFunctionForMemory() throws Exception {
    assumeTrue(Files.isExecutable(Path.of("/bin/zsh")), "zsh is not installed");
    var file = script("zsh");

    var loaded =
        shell(
            "/bin/zsh",
            "-f",
            "-c",
            "autoload -U compinit && compinit -u -D && source '"
                + file
                + "' && print -r -- \"${_comps[memory]}\"");
    assertThat(loaded.status()).as(loaded.out()).isZero();
    assertThat(loaded.out().strip()).as(loaded.out()).isNotEmpty();
  }
}
