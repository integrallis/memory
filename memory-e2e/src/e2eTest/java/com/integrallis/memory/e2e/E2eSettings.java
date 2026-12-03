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

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Optional;

/**
 * What the {@code e2eTest} Gradle task passes in ({@code memory-e2e/build.gradle.kts}). Each value
 * is required: a suite run outside that task would otherwise test whatever jar happened to be lying
 * around.
 */
final class E2eSettings {

  private E2eSettings() {}

  /** The bootJar built by {@code :memory-server:bootJar}. */
  static Path bootJar() {
    var jar = Path.of(require("memory.e2e.bootJar"));
    if (!Files.isRegularFile(jar)) {
      throw new IllegalStateException("memory.e2e.bootJar is not a file: " + jar);
    }
    return jar;
  }

  /**
   * The {@code memory} launcher {@code :memory-cli:installDist} installs, which the {@code cli}
   * step runs ({@link CliStep}); {@code -Pe2e.cli=...} names another.
   */
  static Path cliLauncher() {
    var launcher = Path.of(require("memory.e2e.cli"));
    if (!Files.isExecutable(launcher)) {
      throw new IllegalStateException("memory.e2e.cli is not an executable: " + launcher);
    }
    return launcher;
  }

  /**
   * The {@code memory-mcp-server} launcher {@code :memory-mcp-server:installDist} installs, which
   * the {@code mcp} step runs ({@link McpStep}).
   */
  static Path mcpLauncher() {
    var launcher = Path.of(require("memory.e2e.mcp"));
    if (!Files.isExecutable(launcher)) {
      throw new IllegalStateException("memory.e2e.mcp is not an executable: " + launcher);
    }
    return launcher;
  }

  /** The toolchain's java executable (JDK 25), the one the build compiles with. */
  static Path java() {
    return Path.of(require("memory.e2e.java"));
  }

  /** Server logs and data directories go here, one directory per scenario. */
  static Path workDir() {
    return Path.of(require("memory.e2e.workDir"));
  }

  /** Where published datasets are cached, outside the repository. */
  static Path datasetCache() {
    return Path.of(require("memory.e2e.datasetCache"));
  }

  /**
   * How long a start may take before it is a failure. Long by default: the first start on a fresh
   * machine downloads the embedder's weights (about 334 MB for embeddinggemma), as the container
   * smoke test allows for with its 1200 s.
   */
  static Duration readyTimeout() {
    return Duration.ofSeconds(Long.getLong("memory.e2e.readyTimeoutSeconds", 1200));
  }

  /**
   * A bearer token for the server, from {@code MEMORY_E2E_TOKEN}, overriding the one the server
   * generates (#187). Unset, {@link RunningServer} reads the generated token from the server's data
   * directory, as a user would.
   */
  static Optional<String> token() {
    return Optional.ofNullable(System.getenv("MEMORY_E2E_TOKEN")).filter(t -> !t.isBlank());
  }

  /**
   * Whether scenarios marked {@code slow} run: {@code -Pe2e.slow=true} with the rest, {@code only}
   * alone. Off by default, so a run on a cold model cache does not spend its time downloading and
   * running generation models.
   */
  static SlowMode slowMode() {
    return SlowMode.parse(System.getProperty("memory.e2e.slow", "false"));
  }

  /** Optional: run only scenarios whose file name contains one of these, comma-separated. */
  static Optional<String> scenarioFilter() {
    return Optional.ofNullable(System.getProperty("memory.e2e.scenario")).filter(s -> !s.isBlank());
  }

  /**
   * The chat replay fixtures on the e2eTest classpath ({@code src/e2eTest/resources/chat-replay}),
   * as a directory a server started with {@code MEMORY_TESTING_CHAT_REPLAY=replay} reads.
   */
  static String chatReplayFixtures() {
    var url = E2eSettings.class.getResource("/chat-replay");
    if (url == null) {
      return "";
    }
    try {
      return Path.of(url.toURI()).toString();
    } catch (java.net.URISyntaxException e) {
      throw new IllegalStateException(e);
    }
  }

  private static String require(String key) {
    var value = System.getProperty(key);
    if (value == null || value.isBlank()) {
      throw new IllegalStateException(
          key + " is not set; run the suite through ./gradlew :memory-e2e:e2eTest");
    }
    return value;
  }
}
