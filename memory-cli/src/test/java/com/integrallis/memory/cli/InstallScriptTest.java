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

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * #404: install.sh — POSIX shell installer tests. These run install.sh with various options and
 * verify the script structure without requiring network access (dry-run mode).
 */
class InstallScriptTest {

  @TempDir Path home;

  private record Exited(int status, String out, String err) {}

  private Exited runInstall(String... args) throws Exception {
    var scriptProp = System.getProperty("memory.install.script");
    var script =
        scriptProp != null ? scriptProp : Path.of("install.sh").toAbsolutePath().toString();
    assertThat(Path.of(script)).as("install.sh must exist at " + script).exists();
    var command = new ArrayList<String>();
    command.add("sh");
    command.add(script);
    command.addAll(List.of(args));
    var builder = new ProcessBuilder(command);
    builder.environment().put("PREFIX", home.toString());
    builder.environment().put("HOME", home.toString());
    var process = builder.start();
    var out = new StringBuilder();
    var err = new StringBuilder();
    try (var stdout =
            new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8));
        var stderr =
            new BufferedReader(
                new InputStreamReader(process.getErrorStream(), StandardCharsets.UTF_8))) {
      String line;
      while ((line = stdout.readLine()) != null) {
        out.append(line).append('\n');
      }
      while ((line = stderr.readLine()) != null) {
        err.append(line).append('\n');
      }
    }
    process.waitFor();
    return new Exited(process.exitValue(), out.toString(), err.toString());
  }

  @Test
  void dryRunPrintsWhatItWouldDo() throws Exception {
    var exited = runInstall("--dry-run", "--version", "v0.0.1");
    assertThat(exited.status()).isZero();
    assertThat(exited.out()).contains("Would install");
  }

  @Test
  void dryRunWithPrefixHonoursIt() throws Exception {
    var exited =
        runInstall("--dry-run", "--prefix", home.resolve("apps").toString(), "--version", "v0.0.1");
    assertThat(exited.status()).isZero();
    assertThat(exited.out()).contains("apps");
  }

  @Test
  void unknownOptionExitsTwo() throws Exception {
    var exited = runInstall("--bogus");
    assertThat(exited.status()).isEqualTo(2);
    assertThat(exited.err()).contains("Unknown option");
  }
}
