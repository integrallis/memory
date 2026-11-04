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
    var java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
    var command = new ArrayList<>(List.of(java, "-cp", System.getProperty("java.class.path")));
    command.add(MemoryCliMain.class.getName());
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
}
