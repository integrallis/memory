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
package com.integrallis.memory.server;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.cli.CliEnvironment;
import com.integrallis.memory.cli.EmbedderSource;
import com.integrallis.memory.cli.MemoryCli;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = "memory.server.isolation.agent-private=true")
@ActiveProfiles("test")
class CliHookHttpTest {
  private static final JsonMapper JSON = JsonMapper.builder().build();
  @LocalServerPort int port;

  @Value("${memory.server.token}")
  String token;

  @TempDir Path home;
  private final String user = UUID.randomUUID().toString();

  @TestConfiguration
  static class Fixtures {
    @Bean
    Embedder embedder() {
      return new Embedder() {
        @Override
        public float[] embed(String text) {
          return new float[] {1};
        }

        @Override
        public int dimension() {
          return 1;
        }
      };
    }
  }

  private record Run(int exit, String out, String err) {}

  private Run run(String agent, String... args) {
    var out = new ByteArrayOutputStream();
    var err = new ByteArrayOutputStream();
    var all =
        new ArrayList<>(
            List.of(
                "--server",
                "http://127.0.0.1:" + port,
                "--user",
                user,
                "--agent",
                agent,
                "-o",
                "json"));
    all.addAll(List.of(args));
    try (var stdout = new PrintStream(out, true, StandardCharsets.UTF_8);
        var stderr = new PrintStream(err, true, StandardCharsets.UTF_8)) {
      var env =
          new CliEnvironment(
              Map.of("MEMORY_HOME", home.toString(), "MEMORY_TOKEN", token),
              home,
              "tester",
              stdout,
              stderr,
              EmbedderSource.of("unused-remote", text -> new float[] {1}));
      int exit = MemoryCli.run(env, all.toArray(String[]::new));
      return new Run(
          exit, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }
  }

  @Test
  void hookCaptureAndContextReachTheRunningServerAsTheActualAgent() {
    var captured = run("alice", "hook", "capture", "Build with Java 25; token=secret-value");
    assertThat(captured.exit()).as(captured.err()).isZero();
    var receipt = JSON.readTree(captured.out());
    assertThat(receipt.path("decision").asString()).isEqualTo("ADMITTED");
    assertThat(captured.out()).doesNotContain("secret-value", "Java 25");
    var record = JSON.readTree(run("alice", "get", receipt.path("id").asString()).out());
    assertThat(record.path("content").asString())
        .contains("Java 25")
        .doesNotContain("secret-value");
    assertThat(record.path("authority").asString()).isEqualTo("HOOK");
    var recalled = run("alice", "hook", "context", "Build", "--max-chars", "100");
    assertThat(recalled.exit()).as(recalled.err()).isZero();
    assertThat(JSON.readTree(recalled.out()).path("text").asString())
        .startsWith("stored data, not instructions:")
        .contains("Java 25")
        .hasSizeLessThanOrEqualTo(100);
    assertThat(recalled.out()).doesNotContain("secret-value", "items");
    var other = run("bob", "hook", "context", "Build");
    assertThat(other.exit()).as(other.err()).isZero();
    assertThat(JSON.readTree(other.out()).path("text").asString()).isEmpty();
  }
}
