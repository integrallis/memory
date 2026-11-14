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
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

/**
 * {@code memory up}: start the memory-server boot jar as a background process and report where it
 * is listening. The server's stdout and stderr are redirected to {@code $MEMORY_HOME/server.log},
 * and its PID is written to {@code $MEMORY_HOME/server.pid} together with the URL it is serving on.
 *
 * <p>The server is started with the same JVM flags the container uses: {@code
 * --add-modules=jdk.incubator.vector} and {@code --enable-native-access=ALL-UNNAMED}. When the
 * {@code --port} option is omitted, a free port is found on the loopback interface.
 */
@Command(
    name = "up",
    mixinStandardHelpOptions = true,
    versionProvider = MemoryCli.Version.class,
    description = {
      "Start a local memory server in the background and report its address.",
      "The server's process writes its PID and URL to $MEMORY_HOME, and logs to server.log."
    })
final class UpCommand extends SubCommand {

  static final String READINESS = "/actuator/health/readiness";
  static final Duration READY_TIMEOUT = Duration.ofSeconds(30);
  static final Duration READY_POLL = Duration.ofMillis(500);

  @Option(names = "--port", description = "The port to listen on (omit to pick a free port).")
  Integer port;

  @Option(
      names = "--data-dir",
      paramLabel = "DIR",
      description = "Directory for the store (default: $MEMORY_HOME/data).")
  String dataDir;

  @Option(
      names = "--boot-jar",
      paramLabel = "JAR",
      description =
          "Path to the memory-server boot jar (default: $MEMORY_BOOT_JAR or ~/.memory/server/memory-server.jar).")
  String bootJar;

  @Option(
      names = "--ready-timeout",
      paramLabel = "SECONDS",
      description = "How long to wait for the server to become ready (default: 30).")
  Integer readyTimeoutSeconds;

  @Override
  CliDocument execute(Invocation invocation) {
    var env = invocation.env();
    var home = env.home();

    // Resolve the boot jar.
    var jar = resolveBootJar(bootJar, env);
    if (!Files.exists(jar)) {
      throw new CliException(ExitCode.USAGE, "boot jar not found: " + jar);
    }
    if (!Files.isRegularFile(jar)) {
      throw new CliException(ExitCode.USAGE, "not a file: " + jar);
    }

    // Resolve or find a port.
    var portValue = port != null ? port : findFreePort();
    var dataDirPath = dataDir != null ? Path.of(dataDir) : home.resolve("data");

    // Ensure the data directory exists.
    try {
      Files.createDirectories(dataDirPath);
    } catch (IOException e) {
      throw new CliException(ExitCode.ERROR, "cannot create data dir: " + e.getMessage());
    }

    // Build the command line.
    var homeBin = Path.of(System.getProperty("java.home"), "bin").toString();
    var command = new ArrayList<String>();
    command.add(Path.of(homeBin, "java").toString());
    command.addAll(
        List.of("--add-modules=jdk.incubator.vector", "--enable-native-access=ALL-UNNAMED"));
    command.addAll(List.of("-jar", jar.toString()));
    command.addAll(List.of("--server.port=" + portValue));

    // Build the environment for the child process.
    var childEnv = new java.util.HashMap<String, String>();
    childEnv.putAll(System.getenv());
    childEnv.put("MEMORY_DATA_DIR", dataDirPath.toString());
    // Ensure the server does not inherit the CLI's token environment by accident.
    childEnv.keySet().removeIf(key -> key.startsWith("MEMORY_") && !key.equals("MEMORY_DATA_DIR"));

    var logFile = home.resolve("server.log");
    var processBuilder = new ProcessBuilder(command);
    processBuilder.environment().putAll(childEnv);
    processBuilder.redirectOutput(logFile.toFile());
    processBuilder.redirectError(ProcessBuilder.Redirect.appendTo(logFile.toFile()));

    Process process;
    try {
      process = processBuilder.start();
    } catch (IOException e) {
      throw new CliException(ExitCode.ERROR, "failed to start server: " + e.getMessage());
    }

    // Poll for readiness.
    var url = "http://127.0.0.1:" + portValue;
    var readyTimeout =
        readyTimeoutSeconds != null ? Duration.ofSeconds(readyTimeoutSeconds) : READY_TIMEOUT;
    var ready = waitForReady(url, readyTimeout);
    if (!ready) {
      process.destroyForcibly();
      throw new CliException(
          ExitCode.ERROR,
          "server did not become ready within " + readyTimeout.getSeconds() + "s; see " + logFile);
    }

    // Write the PID and URL files.
    var pidFile = home.resolve("server.pid");
    var urlFile = home.resolve("server.url");
    try {
      Files.writeString(pidFile, String.valueOf(process.pid()));
      Files.writeString(urlFile, url);
    } catch (IOException e) {
      process.destroyForcibly();
      throw new CliException(ExitCode.ERROR, "failed to write PID/URL files: " + e.getMessage());
    }

    // The server is running; return its address.
    var fields = new LinkedHashMap<String, Object>();
    fields.put("url", url);
    fields.put("pid", process.pid());
    fields.put("dataDir", dataDirPath.toString());
    fields.put("logFile", logFile.toString());
    fields.put("pidFile", pidFile.toString());
    return CliDocument.of("up", fields, url);
  }

  /** Finds the boot jar from flag → env → default. */
  private static Path resolveBootJar(String flag, CliEnvironment env) {
    if (flag != null && !flag.isBlank()) {
      return Path.of(flag).toAbsolutePath().normalize();
    }
    var fromEnv = System.getenv("MEMORY_BOOT_JAR");
    if (fromEnv != null && !fromEnv.isBlank()) {
      return Path.of(fromEnv).toAbsolutePath().normalize();
    }
    // Default: the server's boot jar built in the same tree, if one exists.
    var homePath = env.home();
    var parent = homePath.getParent();
    var defaultPath = parent != null ? parent.resolve("server/memory-server.jar") : null;
    if (defaultPath != null && Files.exists(defaultPath)) {
      return defaultPath;
    }
    // Second fallback: a sibling to the CLI jar.
    var cliJar =
        Path.of(UpCommand.class.getProtectionDomain().getCodeSource().getLocation().getPath())
            .getParent();
    if (cliJar != null) {
      var sibling = cliJar.resolve("memory-server.jar");
      if (Files.exists(sibling)) {
        return sibling;
      }
    }
    return homePath.resolve("server/memory-server.jar");
  }

  /** Finds a free local port. */
  private static int findFreePort() {
    try (var socket = new ServerSocket(0)) {
      return socket.getLocalPort();
    } catch (IOException e) {
      throw new CliException(ExitCode.ERROR, "cannot find a free port: " + e.getMessage());
    }
  }

  /** Polls the readiness endpoint until it answers 200 or the timeout expires. */
  private static boolean waitForReady(String baseUrl, Duration timeout) {
    var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    var request =
        HttpRequest.newBuilder()
            .uri(URI.create(baseUrl + READINESS))
            .timeout(Duration.ofSeconds(2))
            .GET()
            .build();
    var deadline = System.currentTimeMillis() + timeout.toMillis();
    while (System.currentTimeMillis() < deadline) {
      try {
        var response = client.send(request, HttpResponse.BodyHandlers.discarding());
        if (response.statusCode() == 200) {
          return true;
        }
      } catch (Exception e) {
        // Server has not yet opened its socket: retry.
      }
      try {
        Thread.sleep(READY_POLL.toMillis());
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return false;
      }
    }
    return false;
  }
}
