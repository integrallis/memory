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

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** #182: {@code memory down} — stop a server started by {@code memory up}. */
class DownCommandTest {

  @TempDir Path home;

  private record Exited(int status, String out, String err) {}

  private Exited memory(String... args) throws Exception {
    return launch(List.of(), MemoryCliMain.class, args);
  }

  private static List<String> launcherFlags() {
    var flags = System.getProperty("memory.cli.jvmArgs", "");
    assertThat(flags).as("the build passes the launcher's JVM flags").isNotBlank();
    return List.of(flags.split(" "));
  }

  private Exited launch(List<String> jvmFlags, Class<?> main, String... args) throws Exception {
    var java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
    var command = new ArrayList<String>();
    command.add(java);
    command.addAll(jvmFlags);
    command.addAll(List.of("-cp", System.getProperty("java.class.path")));
    command.add(main.getName());
    command.addAll(List.of(args));
    var builder = new ProcessBuilder(command);
    builder.environment().keySet().removeIf(key -> key.startsWith("MEMORY_"));
    builder.environment().put("MEMORY_HOME", home.toString());
    var process = builder.start();
    process.getOutputStream().close();
    var out = process.getInputStream().readAllBytes();
    var err = process.getErrorStream().readAllBytes();
    assertThat(process.waitFor(30, TimeUnit.SECONDS)).isTrue();
    return new Exited(
        process.exitValue(),
        new String(out, StandardCharsets.UTF_8),
        new String(err, StandardCharsets.UTF_8));
  }

  @Test
  void downCommandListedInHelp() throws Exception {
    var exited = memory("--help");
    assertThat(exited.status()).isZero();
    assertThat(exited.out()).contains("down");
    assertThat(exited.out()).contains("Stop");
  }

  @Test
  void downHelpShowsOptions() throws Exception {
    var exited = memory("down", "--help");
    assertThat(exited.status()).isZero();
    assertThat(exited.out()).contains("--pid-file");
  }

  @Test
  void downWithNoPidFile_reportsNotRunning() throws Exception {
    var exited = memory("down");
    assertThat(exited.status()).isEqualTo(ExitCode.USAGE.code());
    assertThat(exited.err()).contains("no server running");
  }

  @Test
  void downWithStalePidFile_reportsNotRunning() throws Exception {
    Files.writeString(home.resolve("server.pid"), "99999999");
    var exited = memory("down");
    assertThat(exited.status()).isEqualTo(ExitCode.USAGE.code());
    assertThat(exited.err())
        .satisfiesAnyOf(
            s -> assertThat(s).contains("not running"), s -> assertThat(s).contains("process"));
  }
}
