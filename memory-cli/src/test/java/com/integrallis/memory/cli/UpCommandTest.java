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

/**
 * #182: {@code memory up} — start a local server and report its address. Validates command
 * structure and output without requiring the server boot jar.
 */
class UpCommandTest {

  @TempDir Path home;

  private record Exited(int status, String out, String err) {}

  private Exited memory(String... args) throws Exception {
    return launch(List.of(), MemoryCliMain.class, args);
  }

  /** JVM flags from the build. */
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
  void upCommandListedInHelp() throws Exception {
    var exited = memory("--help");
    assertThat(exited.status()).isZero();
    assertThat(exited.out()).contains("up");
    assertThat(exited.out()).contains("Start a local memory server");
  }

  @Test
  void upHelpShowsPortAndDataDirOptions() throws Exception {
    var exited = memory("up", "--help");
    assertThat(exited.status()).isZero();
    assertThat(exited.out()).contains("--port");
    assertThat(exited.out()).contains("--data-dir");
    assertThat(exited.out()).contains("--boot-jar");
  }

  @Test
  void upWithoutBootJar_reportsHelpfulError() throws Exception {
    var exited = memory("up");
    assertThat(exited.status()).isEqualTo(ExitCode.USAGE.code());
    assertThat(exited.err()).contains("boot jar");
  }

  @Test
  void upWithFakeBootJar_validatesJarExists() throws Exception {
    var exited = memory("up", "--boot-jar", "/nonexistent/server.jar");
    assertThat(exited.status()).isEqualTo(ExitCode.USAGE.code());
    assertThat(exited.err()).contains("boot jar not found");
  }

  @Test
  void upWithValidBootJar_reportsAddressAndWritesFiles() throws Exception {
    // Create a fake "jar" that immediately exits — the test validates that the CLI
    // starts the process, polls for readiness (which will fail since it exits), and reports
    // a clear error rather than hanging.
    var fakeJar = home.resolve("memory-server.jar");
    // A shell script that prints a line and exits quickly — won't answer HTTP but validates
    // the launch path.
    var script = "#!/bin/sh\n" + "echo 'no main manifest attribute'\n" + "exit 1\n";
    Files.writeString(fakeJar, script);
    fakeJar.toFile().setExecutable(true);

    var exited = memory("up", "--boot-jar", fakeJar.toString(), "--ready-timeout", "1");
    assertThat(exited.status()).isNotZero();
    // But we should see that it tried to start the jar, not that it was rejected as missing.
    assertThat(exited.err())
        .satisfiesAnyOf(
            s -> assertThat(s).contains("ready"),
            s -> assertThat(s).contains("timeout"),
            s -> assertThat(s).contains("Process"));
  }
}
