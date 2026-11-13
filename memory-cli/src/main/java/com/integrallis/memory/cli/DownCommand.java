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
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Optional;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

/**
 * {@code memory down}: stop a local memory server started by {@code memory up}. Reads the PID from
 * {@code $MEMORY_HOME/server.pid} (or the file named by {@code --pid-file}), sends {@code SIGTERM}
 * and waits for the process to exit. With no running process, or a PID that no longer exists, it
 * reports a clear message and exits with {@link ExitCode#USAGE}.
 */
@Command(
    name = "down",
    mixinStandardHelpOptions = true,
    versionProvider = MemoryCli.Version.class,
    description = "Stop the local memory server started by 'memory up'.")
final class DownCommand extends SubCommand {

  @Option(
      names = "--pid-file",
      paramLabel = "FILE",
      description = "File holding the server's PID (default: $MEMORY_HOME/server.pid).")
  String pidFile;

  @Option(
      names = "--wait",
      paramLabel = "SECONDS",
      description = "How long to wait for the process to exit (default: 10).")
  Integer waitSeconds;

  @Override
  CliDocument execute(Invocation invocation) {
    var env = invocation.env();
    var home = env.home();
    var pidPath = pidFile != null ? Path.of(pidFile) : home.resolve("server.pid");

    if (!Files.exists(pidPath)) {
      throw new CliException(ExitCode.USAGE, "no server running: " + pidPath + " does not exist");
    }

    long pid;
    try {
      var text = Files.readString(pidPath).trim();
      pid = Long.parseLong(text);
    } catch (IOException e) {
      throw new CliException(ExitCode.ERROR, "cannot read PID file: " + e.getMessage());
    } catch (NumberFormatException e) {
      throw new CliException(ExitCode.ERROR, "invalid PID in " + pidPath);
    }

    var osProcess = Optional.ofNullable(ProcessHandle.of(pid).orElse(null));
    if (osProcess.isEmpty() || !osProcess.get().isAlive()) {
      // Clean up stale files.
      try {
        Files.deleteIfExists(pidPath);
        var urlFile = home.resolve("server.url");
        Files.deleteIfExists(urlFile);
      } catch (IOException ignored) {
      }
      throw new CliException(ExitCode.USAGE, "server (pid " + pid + ") is not running");
    }

    osProcess.get().destroy();

    var wait = waitSeconds != null ? waitSeconds : 10;
    var deadline = System.currentTimeMillis() + wait * 1000L;
    boolean exited = false;
    while (System.currentTimeMillis() < deadline) {
      if (!osProcess.get().isAlive()) {
        exited = true;
        break;
      }
      try {
        Thread.sleep(200);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        break;
      }
    }

    if (!exited) {
      osProcess.get().destroyForcibly();
    }

    // Clean up state files.
    try {
      Files.deleteIfExists(pidPath);
      var urlFile = home.resolve("server.url");
      Files.deleteIfExists(urlFile);
    } catch (IOException ignored) {
    }

    var fields = new LinkedHashMap<String, Object>();
    fields.put("pid", pid);
    fields.put("exited", exited);
    return CliDocument.of("down", fields, "stopped server (pid " + pid + ")");
  }
}
