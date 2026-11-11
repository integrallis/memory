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
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

/**
 * The real entry point in a child JVM, so the process exit status, the environment and the two
 * streams are the operating system's and not an in-process stand-in.
 */
class ChildProcessTest {

  @TempDir Path home;

  private record Exited(int status, String out, String err) {}

  private Exited memory(String... args) throws Exception {
    return launch(List.of(), MemoryCliMain.class, args);
  }

  /** The JVM flags the {@code memory} launcher starts with, from the build that writes it. */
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
    assertThat(process.waitFor(60, TimeUnit.SECONDS)).isTrue();
    return new Exited(
        process.exitValue(),
        new String(out, StandardCharsets.UTF_8),
        new String(err, StandardCharsets.UTF_8));
  }

  @Test
  void configAgainstATempStoreExitsZeroWithJsonOnStdout() throws Exception {
    var store = home.resolve("store-a");
    var exited = memory("--store", store.toString(), "config", "--show-source", "-o", "json");

    assertThat(exited.status()).as(exited.err()).isZero();
    var json = JsonMapper.builder().build().readTree(exited.out());
    assertThat(json.get("settings").get("store").asString()).isEqualTo(store.toString());
    assertThat(json.get("sources").get("store").asString()).isEqualTo("flag");
    assertThat(json.get("backend").get("reported").get("storeExists").asString())
        .isEqualTo("false");
  }

  /**
   * #199: the writer lock is the operating system's, so it holds across processes. This process
   * takes it; a child that opens the same store is refused, including a read command whose startup
   * maintenance could otherwise mutate the live writer's logs. The children run with the launcher's
   * flags because the persisted vector index searches with the Vector API.
   */
  @Test
  void aSecondWriterProcessIsRefused() throws Exception {
    var store = home.resolve("locked");
    var first =
        launch(
            launcherFlags(),
            StubEmbedderMain.class,
            "--store",
            store.toString(),
            "remember",
            "first");
    assertThat(first.status()).as(first.err()).isZero();

    var held = StoreLock.acquire(store);
    try {
      var refused =
          launch(
              launcherFlags(),
              StubEmbedderMain.class,
              "--store",
              store.toString(),
              "remember",
              "x");
      assertThat(refused.status()).as(refused.err()).isEqualTo(ExitCode.BUSY.code());
      assertThat(refused.err())
          .contains("another memory process")
          .contains(store.resolve(StoreLock.FILE).toString());

      var read =
          launch(launcherFlags(), StubEmbedderMain.class, "--store", store.toString(), "list");
      assertThat(read.status()).as(read.err()).isEqualTo(ExitCode.BUSY.code());
    } finally {
      held.close();
    }
    var released =
        launch(
            launcherFlags(), StubEmbedderMain.class, "--store", store.toString(), "remember", "y");
    assertThat(released.status()).as(released.err()).isZero();
  }

  @Test
  void aLibraryWriterAlsoExcludesCliProcesses() throws Exception {
    var store = home.resolve("library");
    var embedder =
        new com.integrallis.memory.api.inference.Embedder() {
          @Override
          public float[] embed(String text) {
            return new float[] {1, 0, 0};
          }

          @Override
          public int dimension() {
            return 3;
          }
        };
    try (var memory =
        com.integrallis.memory.facade.Memory.builder()
            .embedder(embedder)
            .persistentIn(store)
            .build()) {
      assertThat(memory.sessions()).isNotNull();
      memory
          .engine()
          .queueProposal(
              com.integrallis.memory.api.model.MemoryScope.of("default", "jordan"),
              "live-proposal",
              List.of(),
              "still held by the owner",
              java.time.Instant.now(),
              memory
                  .engine()
                  .erasureEpoch(
                      com.integrallis.memory.api.model.MemoryScope.of("default", "jordan")));
      var log = store.resolve("memories.log");
      var before = java.nio.file.Files.readAllBytes(log);
      // A refused alias must not close a second channel and release the first POSIX lock.
      var alias = java.nio.file.Files.createSymbolicLink(home.resolve("alias"), store);
      org.assertj.core.api.Assertions.assertThatThrownBy(() -> StoreLock.acquire(alias))
          .isInstanceOf(CliException.class);
      var refused =
          launch(
              launcherFlags(),
              StubEmbedderMain.class,
              "--store",
              store.toString(),
              "remember",
              "x");
      assertThat(refused.status()).as(refused.err()).isEqualTo(ExitCode.BUSY.code());
      var read =
          launch(launcherFlags(), StubEmbedderMain.class, "--store", store.toString(), "list");
      assertThat(read.status()).as(read.err()).isEqualTo(ExitCode.BUSY.code());
      assertThat(java.nio.file.Files.readAllBytes(log)).isEqualTo(before);
    }
    var released =
        launch(
            launcherFlags(), StubEmbedderMain.class, "--store", store.toString(), "remember", "y");
    assertThat(released.status()).as(released.err()).isZero();
  }

  @Test
  void theEnvironmentIsRead() throws Exception {
    var exited = memory("config", "--show-source", "-o", "json");
    assertThat(exited.status()).isZero();
    var json = JsonMapper.builder().build().readTree(exited.out());
    assertThat(json.get("settings").get("store").asString())
        .isEqualTo(home.resolve("store").toString());
  }

  @Test
  void theProcessStatusIsTheDocumentedExitCode() throws Exception {
    assertThat(memory("--bogus").status()).isEqualTo(2);
    assertThat(memory("profile", "show", "nope").status()).isEqualTo(6);
    assertThat(memory("--store", home.toString(), "--server", "http://x", "config").status())
        .isEqualTo(2);

    var created = memory("--tenant", "acme", "profile", "create", "work");
    assertThat(created.status()).isZero();
    assertThat(memory("--tenant", "acme", "profile", "create", "work").status()).isEqualTo(4);
  }

  @Test
  void stdoutCarriesOnlyTheDocumentAndStderrOnlyTheError() throws Exception {
    var failed = memory("profile", "show", "nope", "-o", "json");
    assertThat(failed.out()).isEmpty();
    assertThat(JsonMapper.builder().build().readTree(failed.err()).get("exit").asInt())
        .isEqualTo(6);
  }

  /**
   * #128 C1: with the launcher's flags the JVM prints its incubator-module warning, and it lands on
   * stderr. Stdout is still exactly one JSON document, so a json consumer reads it unharmed.
   */
  @Test
  void theIncubatorWarningGoesToStderrAndStdoutStaysJson() throws Exception {
    var exited =
        launch(
            launcherFlags(),
            MemoryCliMain.class,
            "--store",
            home.resolve("s").toString(),
            "config",
            "-o",
            "json");
    assertThat(exited.status()).as(exited.err()).isZero();
    assertThat(exited.err()).contains("incubator").contains("jdk.incubator.vector");
    assertThat(exited.out()).doesNotContain("WARNING");
    var json = JsonMapper.builder().build().readTree(exited.out());
    assertThat(json.get("v").asInt()).isEqualTo(1);
  }

  /**
   * The same through commands that embed, with the flags the launcher uses: every stdout line of
   * NDJSON parses, and the warning is only on stderr.
   */
  @Test
  void embeddingCommandsKeepStdoutMachineReadableUnderTheLauncherFlags() throws Exception {
    var store = home.resolve("store").toString();
    var remembered =
        launch(
            launcherFlags(),
            StubEmbedderMain.class,
            "--store",
            store,
            "remember",
            "The office is in Leeds.",
            "-o",
            "json");
    assertThat(remembered.status()).as(remembered.err()).isZero();
    assertThat(remembered.err()).contains("jdk.incubator.vector");
    var json = JsonMapper.builder().build();
    assertThat(json.readTree(remembered.out()).get("kind").asString()).isEqualTo("remembered");

    var recalled =
        launch(
            launcherFlags(),
            StubEmbedderMain.class,
            "--store",
            store,
            "recall",
            "office",
            "-o",
            "ndjson");
    assertThat(recalled.status()).as(recalled.err()).isZero();
    var lines = recalled.out().lines().toList();
    assertThat(lines).isNotEmpty();
    for (var line : lines) {
      assertThat(json.readTree(line).get("v").asInt()).as(line).isEqualTo(1);
    }

    var missing =
        launch(
            launcherFlags(),
            StubEmbedderMain.class,
            "--store",
            store,
            "get",
            "mem-nope",
            "-o",
            "ndjson");
    assertThat(missing.status()).isEqualTo(6);
    assertThat(missing.out()).isEmpty();
    // In NDJSON the error document is one stderr line of its own, after the JVM's warning.
    var errorLine =
        missing.err().lines().filter(line -> line.startsWith("{")).findFirst().orElseThrow();
    assertThat(json.readTree(errorLine).get("exit").asInt()).isEqualTo(6);
  }
}
