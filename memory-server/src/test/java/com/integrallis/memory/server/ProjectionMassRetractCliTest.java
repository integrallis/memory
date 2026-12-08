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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.json.JsonMapper;

/**
 * #623, owner decision 2026-12-07: {@code memory sync} against a real server deleting more than the
 * server's unconfirmed bound (10) is refused with exit 4 and nothing retracted; with {@code
 * --allow-mass-retract} the same sync retracts every deleted file.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = "memory.server.projection.write-back=true")
@ActiveProfiles("test")
class ProjectionMassRetractCliTest {

  /** One axis per distinct text, so no two memories are near-duplicates of each other. */
  @TestConfiguration
  static class Toys {
    @Bean
    Embedder embedder() {
      var axes = new ConcurrentHashMap<String, Integer>();
      return new Embedder() {
        @Override
        public float[] embed(String text) {
          var vector = new float[64];
          vector[axes.computeIfAbsent(text, t -> axes.size() % 64)] = 1;
          return vector;
        }

        @Override
        public int dimension() {
          return 64;
        }
      };
    }
  }

  private static final JsonMapper JSON = JsonMapper.builder().build();

  @LocalServerPort private int port;
  @Autowired private Embedder embedder;
  @TempDir Path home;

  /** The server's API token (#187), which every remote command sends. */
  @org.springframework.beans.factory.annotation.Value("${memory.server.token}")
  String token;

  private record Run(int exit, String out, String err) {}

  private Run memory(String... args) {
    var all = new ArrayList<String>(List.of("--server", "http://127.0.0.1:" + port));
    all.addAll(List.of(args));
    var out = new ByteArrayOutputStream();
    var err = new ByteArrayOutputStream();
    int exit;
    try (var o = new PrintStream(out, true, StandardCharsets.UTF_8);
        var e = new PrintStream(err, true, StandardCharsets.UTF_8)) {
      exit =
          MemoryCli.run(
              new CliEnvironment(
                  Map.of("MEMORY_HOME", home.toString(), "MEMORY_TOKEN", token),
                  home,
                  "mass-jordan",
                  o,
                  e,
                  EmbedderSource.of("the server's embedder", embedder)),
              all.toArray(String[]::new));
    }
    return new Run(
        exit, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
  }

  @Test
  void aRemoteSyncDeletingMoreThanTenIsRefusedWithoutTheFlagAndAppliedWithIt() throws Exception {
    var ids = new ArrayList<String>();
    for (var i = 0; i < 11; i++) {
      var run =
          memory("remember", "Mass retraction fixture memory number " + i + ".", "-o", "json");
      assertThat(run.exit()).as(run.err()).isZero();
      ids.add(JSON.readTree(run.out()).get("memory").get("id").asString());
    }
    var dir = home.resolve(".memory");
    var first = memory("sync", dir.toString(), "-o", "json");
    assertThat(first.exit()).as(first.err()).isZero();
    for (var id : ids) {
      Files.delete(dir.resolve(id + ".md"));
    }

    var refused = memory("sync", dir.toString(), "-o", "json");

    assertThat(refused.exit()).as(refused.out()).isEqualTo(4);
    assertThat(refused.err()).contains("11 record files").contains("allowMassRetract");
    for (var id : ids) {
      assertThat(memory("get", id, "-o", "json").out()).doesNotContain("RETRACTED");
      assertThat(dir.resolve(id + ".md")).doesNotExist();
    }

    var confirmed = memory("sync", dir.toString(), "--allow-mass-retract", "-o", "json");

    assertThat(confirmed.exit()).as(confirmed.err()).isZero();
    assertThat(JSON.readTree(confirmed.out()).get("counts").get("RETRACTED").asInt()).isEqualTo(11);
  }
}
