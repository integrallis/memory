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
import com.fasterxml.jackson.databind.node.MissingNode;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/**
 * The {@code cli} step: the {@code memory} command line, as installed ({@code
 * :memory-cli:installDist}), run as its own process in remote mode against the running server,
 * exactly as a user at a shell runs it.
 *
 * <p>The command is {@code <launcher> --server <the server's URL> [--user U] [--tenant T] args...}.
 * The server's token goes in {@code MEMORY_TOKEN}, as a user would set it; {@code MEMORY_HOME} is a
 * directory of the scenario's own, so no profile of the machine running the suite is read. A step's
 * {@code env} adds variables (such as {@code MEMORY_ERASURE_CREDENTIAL}).
 *
 * <p>The answer is a {@link ServerClient.Response} so the usual expectations apply: {@code status}
 * is the process's exit code (default expectation 0), {@code body} is stdout parsed as JSON, or
 * stderr's JSON error document when stdout is empty (commands run with {@code -o json}), and {@code
 * raw} is stdout then stderr, for {@code contains} and {@code excludes}.
 */
final class CliStep {

  private static final Duration TIMEOUT = Duration.ofMinutes(5);

  private final Path launcher;
  private final String server;
  private final Optional<String> token;
  private final Path home;

  CliStep(Path launcher, String server, Optional<String> token, Path home) {
    this.launcher = launcher;
    this.server = server;
    this.token = token;
    this.home = home;
  }

  /** The process's command line for a step's arguments. */
  List<String> command(JsonNode args) {
    var command = new ArrayList<String>();
    command.add(launcher.toString());
    command.add("--server");
    command.add(server);
    if (args.hasNonNull("user")) {
      command.add("--user");
      command.add(args.get("user").asText());
    }
    if (args.hasNonNull("tenant")) {
      command.add("--tenant");
      command.add(args.get("tenant").asText());
    }
    args.path("args").forEach(arg -> command.add(arg.asText()));
    return command;
  }

  /** Runs the step's command and answers its exit code and output. */
  ServerClient.Response run(JsonNode args) {
    var command = command(args);
    var builder = new ProcessBuilder(command);
    var environment = builder.environment();
    // The suite's own shell decides nothing: no token, profile or backend of its own leaks in.
    environment.keySet().removeIf(name -> name.startsWith("MEMORY_"));
    try {
      Files.createDirectories(home);
      environment.put("MEMORY_HOME", home.toString());
      token.ifPresent(value -> environment.put("MEMORY_TOKEN", value));
      args.path("env")
          .properties()
          .forEach(e -> environment.put(e.getKey(), e.getValue().asText()));
      var out = Files.createTempFile(home, "cli-", ".out");
      var err = Files.createTempFile(home, "cli-", ".err");
      builder.redirectOutput(out.toFile());
      builder.redirectError(err.toFile());
      var process = builder.start();
      if (!process.waitFor(TIMEOUT.toSeconds(), TimeUnit.SECONDS)) {
        process.destroyForcibly();
        throw new AssertionError("the command line did not finish in " + TIMEOUT + ": " + command);
      }
      var stdout = Files.readString(out, StandardCharsets.UTF_8);
      var stderr = Files.readString(err, StandardCharsets.UTF_8);
      System.out.printf(
          "[e2e] cli exit %d%n[e2e] cli stdout: %s%n[e2e] cli stderr: %s%n",
          process.exitValue(), stdout.strip(), stderr.strip());
      return new ServerClient.Response(
          process.exitValue(),
          stdout + "\n" + stderr,
          parsed(stdout.isBlank() ? stderr : stdout),
          java.net.http.HttpHeaders.of(Map.of(), (name, value) -> true));
    } catch (IOException e) {
      throw new UncheckedIOException("cannot run " + command, e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("interrupted running " + command, e);
    }
  }

  private static JsonNode parsed(String text) {
    try {
      var tree = ServerClient.JSON.readTree(text);
      return tree == null ? MissingNode.getInstance() : tree;
    } catch (IOException notJson) {
      return MissingNode.getInstance();
    }
  }
}
