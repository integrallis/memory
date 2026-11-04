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
package com.integrallis.memory.e2e;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/**
 * memory-server's bootJar running as its own process, as a user runs it.
 *
 * <p>The launch line is the container's ({@code memory-server/docker/Dockerfile}, ENTRYPOINT): the
 * toolchain's {@code java} with {@code --add-modules=jdk.incubator.vector} and {@code
 * --enable-native-access=ALL-UNNAMED}, then {@code -jar}. Nothing pins the JIT at C1, which is what
 * Boot's optimized launch does and why {@code memory-server/build.gradle.kts} turns it off for
 * bootRun. The data directory is {@code MEMORY_DATA_DIR}, read by {@code application.yml} as {@code
 * memory.server.data-dir}; the port is {@code --server.port}, a free one picked here.
 *
 * <p>Readiness is judged by HTTP status only: {@code GET /api/v1/config} answering 200, as {@code
 * memory-server/docker/smoke-test.sh} does. A process that exits first fails at once with its log.
 * Stdout and stderr go to files under the work directory, and their tails are attached to any
 * failure through {@link #describeLogs()}. The process is stopped by {@link #close()} and, should
 * the test JVM die first, by a shutdown hook.
 */
final class RunningServer implements AutoCloseable {

  /** The two flags the Dockerfile's ENTRYPOINT passes on every launch. */
  static final List<String> JVM_FLAGS =
      List.of("--add-modules=jdk.incubator.vector", "--enable-native-access=ALL-UNNAMED");

  private final Path java;
  private final Path jar;
  private final Path dataDir;
  private final Path logDir;
  private final Map<String, String> env;
  private final Duration readyTimeout;
  private final Thread hook;
  private Process process;
  private int port;
  private int starts;
  private ServerClient client;
  private JsonNode config;
  private Duration lastStartup = Duration.ZERO;

  private RunningServer(
      Path java,
      Path jar,
      Path dataDir,
      Path logDir,
      Map<String, String> env,
      Duration readyTimeout) {
    this.java = java;
    this.jar = jar;
    this.dataDir = dataDir;
    this.logDir = logDir;
    this.env = env;
    this.readyTimeout = readyTimeout;
    this.hook = new Thread(this::destroy, "memory-e2e-server-stop");
    Runtime.getRuntime().addShutdownHook(hook);
  }

  /**
   * Starts the server and waits until it is ready.
   *
   * @param name a label for the log directory, usually the scenario's name
   * @param env environment for the server on top of this JVM's; {@code MEMORY_DATA_DIR} is set to a
   *     fresh directory unless {@code env} names it, and an empty value unsets it; {@code
   *     ${dataDir}} in a value is that directory
   */
  static RunningServer start(String name, Map<String, String> env) {
    var work = E2eSettings.workDir().resolve(name);
    try {
      Files.createDirectories(work);
      var data = Files.createTempDirectory(work, "data-");
      var server =
          new RunningServer(
              E2eSettings.java(),
              E2eSettings.bootJar(),
              data,
              work,
              new LinkedHashMap<>(env),
              E2eSettings.readyTimeout());
      try {
        server.launch();
      } catch (RuntimeException | Error e) {
        server.close();
        throw e;
      }
      return server;
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** Stops the process and starts it again on the same data directory and environment. */
  void restart() {
    stop();
    launch();
  }

  ServerClient client() {
    return client;
  }

  /** The {@code data} object of {@code GET /api/v1/config} as fetched at the latest start. */
  JsonNode config() {
    return config;
  }

  Path dataDir() {
    return dataDir;
  }

  Duration lastStartup() {
    return lastStartup;
  }

  private void launch() {
    port = freePort();
    starts++;
    var command = new ArrayList<String>();
    command.add(java.toString());
    command.addAll(JVM_FLAGS);
    command.add("-jar");
    command.add(jar.toString());
    command.add("--server.port=" + port);
    var builder = new ProcessBuilder(command);
    var environment = builder.environment();
    environment.put("MEMORY_DATA_DIR", dataDir.toString());
    env.forEach(
        (key, value) -> {
          if (value == null || value.isEmpty()) {
            environment.remove(key);
          } else {
            environment.put(key, value.replace("${dataDir}", dataDir.toString()));
          }
        });
    builder.redirectOutput(stdout().toFile());
    builder.redirectError(stderr().toFile());
    System.out.printf(
        "[e2e] start #%d: %s (MEMORY_DATA_DIR=%s, overrides %s)%n",
        starts, String.join(" ", command), environment.getOrDefault("MEMORY_DATA_DIR", ""), env);
    var began = System.nanoTime();
    try {
      process = builder.start();
    } catch (IOException e) {
      throw new UncheckedIOException("cannot start " + command, e);
    }
    client = new ServerClient("http://127.0.0.1:" + port, E2eSettings.token());
    awaitReady();
    lastStartup = Duration.ofNanos(System.nanoTime() - began);
    config = client.get("/api/v1/config").body().path("data");
    System.out.printf(
        "[e2e] ready after %ds on port %d; /api/v1/config:%n%s%n",
        lastStartup.toSeconds(), port, config.toPrettyString());
  }

  /** Polls /api/v1/config until it answers 200; by status only, never by body. */
  private void awaitReady() {
    var deadline = System.nanoTime() + readyTimeout.toNanos();
    var last = "no answer";
    while (System.nanoTime() < deadline) {
      if (!process.isAlive()) {
        throw new AssertionError(
            "memory-server exited with status "
                + process.exitValue()
                + " before /api/v1/config answered\n"
                + describeLogs());
      }
      var status = client.statusOf("/api/v1/config");
      if (status.isPresent() && status.get() == 200) {
        return;
      }
      last = status.map(s -> "HTTP " + s).orElse("no answer");
      try {
        Thread.sleep(500);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new AssertionError("interrupted waiting for memory-server", e);
      }
    }
    throw new AssertionError(
        "memory-server did not answer 200 on /api/v1/config within "
            + readyTimeout.toSeconds()
            + "s (last: "
            + last
            + ")\n"
            + describeLogs());
  }

  /** Stops the process: a polite request first, then a kill. Idempotent. */
  void stop() {
    if (process == null) {
      return;
    }
    process.descendants().forEach(ProcessHandle::destroy);
    process.destroy();
    try {
      if (!process.waitFor(30, TimeUnit.SECONDS)) {
        process.descendants().forEach(ProcessHandle::destroyForcibly);
        process.destroyForcibly().waitFor(30, TimeUnit.SECONDS);
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      process.destroyForcibly();
    }
    process = null;
  }

  private void destroy() {
    var running = process;
    if (running != null) {
      running.descendants().forEach(ProcessHandle::destroyForcibly);
      running.destroyForcibly();
    }
  }

  @Override
  public void close() {
    stop();
    try {
      Runtime.getRuntime().removeShutdownHook(hook);
    } catch (IllegalStateException alreadyShuttingDown) {
      // The hook is running or about to; it does the same thing.
    }
  }

  private Path stdout() {
    return logDir.resolve("server-" + starts + ".out.log");
  }

  private Path stderr() {
    return logDir.resolve("server-" + starts + ".err.log");
  }

  /** The log files of the current start, with the last lines of each. */
  String describeLogs() {
    var out = new StringBuilder();
    for (var file : List.of(stdout(), stderr())) {
      out.append("---- ").append(file).append(" (tail) ----\n");
      out.append(tail(file, 60)).append('\n');
    }
    return out.toString();
  }

  private static String tail(Path file, int lines) {
    try {
      if (!Files.exists(file)) {
        return "(absent)";
      }
      var all = Files.readAllLines(file);
      return String.join("\n", all.subList(Math.max(0, all.size() - lines), all.size()));
    } catch (IOException | UncheckedIOException e) {
      return "(unreadable: " + e.getMessage() + ")";
    }
  }

  private static int freePort() {
    try (var socket = new ServerSocket(0)) {
      socket.setReuseAddress(true);
      return socket.getLocalPort();
    } catch (IOException e) {
      throw new UncheckedIOException("no free port", e);
    }
  }

  /** The configured value of one /config key, if the server reports it. */
  Optional<String> configValue(String key) {
    var node = config.get(key);
    return node == null || node.isNull() ? Optional.empty() : Optional.of(node.asText());
  }
}
