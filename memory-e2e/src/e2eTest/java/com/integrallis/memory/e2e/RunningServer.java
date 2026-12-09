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
 * <p>Readiness is judged by HTTP status only: {@code GET /actuator/health/readiness} answering 200,
 * as {@code memory-server/docker/smoke-test.sh} does; it is the one path the server serves without
 * its API token (#187). The token is then read as a user reads it, from {@code <data-dir>/token},
 * and sent on every request. A process that exits first fails at once with its log. Stdout and
 * stderr go to files under the work directory, and their tails are attached to any failure through
 * {@link #describeLogs()}. The process is stopped by {@link #close()} and, should the test JVM die
 * first, by a shutdown hook.
 */
final class RunningServer implements AutoCloseable {

  /** The two flags the Dockerfile's ENTRYPOINT passes on every launch. */
  static final List<String> JVM_FLAGS =
      List.of("--add-modules=jdk.incubator.vector", "--enable-native-access=ALL-UNNAMED");

  /** The readiness probe, open without a token (#187). */
  static final String READINESS = "/actuator/health/readiness";

  /** The server's security settings (#187), never inherited from the shell running the suite. */
  static final List<String> SECURITY_VARIABLES =
      List.of(
          "MEMORY_TOKEN",
          "MEMORY_AUTH",
          "MEMORY_BIND",
          "MEMORY_PRINCIPALS_FILE",
          "MEMORY_IDENTITY",
          "MEMORY_ALLOWED_ORIGINS",
          "MEMORY_ALLOWED_HOSTS");

  private final Path java;
  private final Path jar;
  private final Path dataDir;
  private final Path logDir;
  private final Map<String, String> env;
  private final Principals principals;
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
      Principals principals,
      Duration readyTimeout) {
    this.java = java;
    this.jar = jar;
    this.dataDir = dataDir;
    this.logDir = logDir;
    this.env = env;
    this.principals = principals;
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
   *     ${dataDir}} in a value is that directory, and {@code ${chatReplayFixtures}} the recorded
   *     model answers under {@code src/e2eTest/resources/chat-replay} (test-only chat replay)
   */
  static RunningServer start(String name, Map<String, String> env) {
    return start(name, env, Principals.NONE);
  }

  /**
   * As {@link #start(String, Map)}, with the scenario's actors (#458 S1): their principals file is
   * written before every start to {@code MEMORY_PRINCIPALS_FILE}, and with {@code
   * MEMORY_AUTH=principals} the client sends the first actor's token by default.
   */
  static RunningServer start(String name, Map<String, String> env, Principals principals) {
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
              principals,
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
    restart(dir -> {});
  }

  /**
   * Stops the process, lets {@code whileStopped} change the data directory, as a crash or an
   * operator would, and starts it again on the same directory and environment.
   */
  void restart(java.util.function.Consumer<Path> whileStopped) {
    restart(whileStopped, Map.of());
  }

  /**
   * As {@link #restart(java.util.function.Consumer)}, with {@code envChanges} applied to the
   * environment for this start and every later one: a switch turned on or off over the same data.
   */
  void restart(java.util.function.Consumer<Path> whileStopped, Map<String, String> envChanges) {
    stop();
    whileStopped.accept(dataDir);
    env.putAll(envChanges);
    launch();
  }

  ServerClient client() {
    return client;
  }

  /** The scenario's actors; {@link Principals#NONE} when it declares none. */
  Principals principals() {
    return principals;
  }

  /** Rewrites the principals file from the actors' current state, while the server runs. */
  void writePrincipals() {
    var file = principalsFile(env);
    if (file.isEmpty()) {
      throw new IllegalStateException(
          "the scenario declares principals but sets no MEMORY_PRINCIPALS_FILE");
    }
    principals.write(file.get());
  }

  private Optional<Path> principalsFile(Map<String, String> environment) {
    var value = environment.get("MEMORY_PRINCIPALS_FILE");
    return value == null || value.isBlank()
        ? Optional.empty()
        : Optional.of(Path.of(value.replace("${dataDir}", dataDir.toString())));
  }

  /** The {@code data} object of {@code GET /api/v1/config} as fetched at the latest start. */
  JsonNode config() {
    return config;
  }

  Path dataDir() {
    return dataDir;
  }

  /** The port of the current start. */
  int port() {
    return port;
  }

  Duration lastStartup() {
    return lastStartup;
  }

  /**
   * Starts the process, retrying on a new port when the one {@link #freePort()} picked was taken by
   * another process between the probe and the server's bind: the probe has to close its socket
   * before the server can bind, so on a machine running other suites the port can go in between
   * (scenario 93, 2026-12-03: "Port 49215 was already in use" on a restart). Any other failure to
   * start, and a third taken port, fail as before.
   */
  private void launch() {
    for (var attempt = 1; ; attempt++) {
      try {
        launchOnce();
        return;
      } catch (AssertionError e) {
        if (attempt >= 3 || !portTakenIn(logText(), port)) {
          throw e;
        }
        System.out.printf(
            "[e2e] port %d was taken before the server bound it; starting again on another%n",
            port);
        stop();
      }
    }
  }

  /** Whether a start's log says its port was already in use when it tried to bind. */
  static boolean portTakenIn(String log, int port) {
    return log.contains("Port " + port + " was already in use");
  }

  private String logText() {
    var out = new StringBuilder();
    for (var file : List.of(stdout(), stderr())) {
      try {
        if (Files.exists(file)) {
          out.append(Files.readString(file)).append('\n');
        }
      } catch (IOException | UncheckedIOException e) {
        // An unreadable log cannot show a taken port; the original failure is rethrown.
      }
    }
    return out.toString();
  }

  private void launchOnce() {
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
    // The secure-by-default settings (#187) come from the scenario or not at all: a MEMORY_TOKEN,
    // MEMORY_AUTH or MEMORY_BIND in the shell that runs the suite would otherwise decide what every
    // scenario tests.
    SECURITY_VARIABLES.forEach(environment::remove);
    environment.put("MEMORY_DATA_DIR", dataDir.toString());
    env.forEach(
        (key, value) -> {
          if (value == null || value.isEmpty()) {
            environment.remove(key);
          } else {
            environment.put(
                key,
                value
                    .replace("${dataDir}", dataDir.toString())
                    .replace("${chatReplayFixtures}", E2eSettings.chatReplayFixtures()));
          }
        });
    if (!principals.isEmpty()) {
      principalsFile(environment).ifPresent(principals::write);
    }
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
    var base = "http://127.0.0.1:" + port;
    client = new ServerClient(base, Optional.empty());
    awaitReady();
    client = new ServerClient(base, token(environment));
    lastStartup = Duration.ofNanos(System.nanoTime() - began);
    var answer = client.get("/api/v1/config");
    if (answer.status() != 200) {
      throw new AssertionError(
          "memory-server is ready but /api/v1/config answered "
              + answer.status()
              + " to this start's token\n"
              + describeLogs());
    }
    config = answer.body().path("data");
    System.out.printf(
        "[e2e] ready after %ds on port %d; /api/v1/config:%n%s%n",
        lastStartup.toSeconds(), port, config.toPrettyString());
  }

  /**
   * The token this start's requests carry (#187): {@code MEMORY_E2E_TOKEN} when set; none when the
   * scenario opts out with {@code MEMORY_AUTH=none}; the scenario's own {@code MEMORY_TOKEN}; else
   * the one the server generated in its data directory, read the way a user reads it. A scenario
   * with neither a data directory nor a token is refused: the server would write {@code
   * ~/.memory/token} into the home directory of whoever runs the suite.
   */
  private Optional<String> token(Map<String, String> environment) {
    var override = E2eSettings.token();
    if (override.isPresent()) {
      return override;
    }
    if ("none".equalsIgnoreCase(environment.getOrDefault("MEMORY_AUTH", "").strip())) {
      return Optional.empty();
    }
    if ("principals".equalsIgnoreCase(environment.getOrDefault("MEMORY_AUTH", "").strip())) {
      // Credential identity (#458 S1): there is no server token, only the actors' credentials.
      return principals.defaultToken();
    }
    var given = environment.get("MEMORY_TOKEN");
    if (given != null && !given.isBlank()) {
      return Optional.of(given.strip());
    }
    var data = environment.get("MEMORY_DATA_DIR");
    if (data == null || data.isBlank()) {
      throw new AssertionError(
          "a scenario without a data directory must set MEMORY_TOKEN or MEMORY_AUTH=none;"
              + " the server would otherwise write ~/.memory/token in this user's home");
    }
    var file = Path.of(data).resolve("token");
    try {
      return Optional.of(Files.readString(file).strip());
    } catch (IOException e) {
      throw new AssertionError(
          "the server is ready but its token file "
              + file
              + " cannot be read: "
              + e
              + "\n"
              + describeLogs(),
          e);
    }
  }

  /**
   * Polls the readiness probe until it answers 200; by status only, never by body. The probe is the
   * one path the server serves without its token (#187), so readiness needs no credential.
   */
  private void awaitReady() {
    var deadline = System.nanoTime() + readyTimeout.toNanos();
    var last = "no answer";
    while (System.nanoTime() < deadline) {
      if (!process.isAlive()) {
        throw new AssertionError(
            "memory-server exited with status "
                + process.exitValue()
                + " before "
                + READINESS
                + " answered\n"
                + describeLogs());
      }
      var status = client.statusOf(READINESS);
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
        "memory-server did not answer 200 on "
            + READINESS
            + " within "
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
