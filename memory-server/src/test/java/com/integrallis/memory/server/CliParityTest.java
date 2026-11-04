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
import com.integrallis.memory.cli.MemoryCli;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * #128 C0 parity gate: every command the CLI's parser defines is run against an embedded store and
 * against this server, booted on a real port, and must exit with the same code and write documents
 * of the same shape. A command added without a case here fails {@link #everyCommandHasACase()}.
 *
 * <p>Shapes are compared, not values: the two modes report different locations by design. Two maps
 * are open by design and compared by presence only: {@code backend.reported}, where the server
 * reports far more than an embedded store can (both must report {@code build} and {@code
 * persistence}), and a profile's {@code settings}, which hold whichever backend was named. YAML is
 * the JSON document re-serialized by the same code, so the cases use JSON and NDJSON.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class CliParityTest {

  @TestConfiguration
  static class Toys {
    @Bean
    Embedder embedder() {
      return new Embedder() {
        @Override
        public float[] embed(String text) {
          var vector = new float[8];
          vector[Math.floorMod(text.hashCode(), 8)] = 1;
          return vector;
        }

        @Override
        public int dimension() {
          return 8;
        }
      };
    }
  }

  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final Set<String> OPEN_MAPS = Set.of("backend.reported", "items[].settings");

  /**
   * The parity cases, keyed by the command they exercise. Each runs, in order, in a fresh home per
   * mode, after the mode's backend flag.
   */
  private static final Map<String, List<List<String>>> CASES = cases();

  @LocalServerPort int port;

  @org.springframework.beans.factory.annotation.Value("${memory.server.token}")
  String token;

  @TempDir Path temp;

  private Path embeddedHome;
  private Path remoteHome;

  private record Run(int exit, String out, String err) {}

  @BeforeEach
  void homes() throws Exception {
    embeddedHome = Files.createDirectories(temp.resolve("embedded-home"));
    remoteHome = Files.createDirectories(temp.resolve("remote-home"));
  }

  private static Map<String, List<List<String>>> cases() {
    var cases = new LinkedHashMap<String, List<List<String>>>();
    cases.put("memory", List.of(List.of(), List.of("-o", "json")));
    cases.put(
        "memory config",
        List.of(
            List.of("config", "-o", "json"),
            List.of("config", "--show-source", "-o", "json"),
            List.of("config", "--local", "--show-source", "-o", "json"),
            List.of("config", "-o", "ndjson"),
            List.of("config", "--bogus", "-o", "json")));
    cases.put("memory profile", List.of(List.of("profile", "-o", "json")));
    cases.put(
        "memory profile create",
        List.of(
            List.of("--tenant", "acme", "profile", "create", "work", "-o", "json"),
            List.of("--tenant", "acme", "profile", "create", "work", "-o", "json"),
            List.of("profile", "create", "../bad", "-o", "json")));
    cases.put(
        "memory profile use",
        List.of(
            List.of("profile", "use", "work", "-o", "json"),
            List.of("profile", "use", "nope", "-o", "json")));
    cases.put(
        "memory profile list",
        List.of(
            List.of("profile", "list", "-o", "json"), List.of("profile", "list", "-o", "ndjson")));
    cases.put(
        "memory profile show",
        List.of(
            List.of("profile", "show", "-o", "json"),
            List.of("profile", "show", "nope", "-o", "json")));
    cases.put("memory schema", List.of(List.of("schema")));
    cases.put(
        "memory completion",
        List.of(List.of("completion", "bash"), List.of("completion", "fish", "-o", "json")));
    return cases;
  }

  @Test
  void everyCommandHasACase() {
    // The command list comes from the schema, which the CLI generates from its own parser.
    var schema = run(embeddedHome, List.of("schema", "-o", "json"));
    assertThat(schema.exit()).isZero();
    var paths = new ArrayList<String>();
    JSON.readTree(schema.out()).get("commands").forEach(c -> paths.add(c.get("path").asString()));
    assertThat(paths).isNotEmpty();
    assertThat(CASES.keySet()).containsExactlyInAnyOrderElementsOf(paths);
  }

  @Test
  void everyCommandBehavesTheSameEmbeddedAndRemote() {
    var store = temp.resolve("store").toString();
    var server = "http://127.0.0.1:" + port;
    CASES.forEach(
        (command, runs) -> {
          for (var args : runs) {
            var label = command + " " + args;
            var embedded = run(embeddedHome, prepend("--store", store, args));
            var remote = run(remoteHome, prepend("--server", server, args));

            assertThat(remote.exit())
                .as(label + " exit; stderr: " + remote.err())
                .isEqualTo(embedded.exit());
            assertSameShape(label + " stdout", embedded.out(), remote.out());
            assertSameShape(label + " stderr", embedded.err(), remote.err());
          }
        });
  }

  @Test
  void bothBackendsReportTheSharedKeysAndTheServerAnswersForThePrincipal() {
    var embedded =
        run(
            embeddedHome,
            prepend("--store", temp.resolve("s").toString(), List.of("config", "-o", "json")));
    var remote =
        run(
            remoteHome,
            prepend(
                "--server",
                "http://127.0.0.1:" + port,
                List.of("--tenant", "acme", "config", "-o", "json")));
    assertThat(embedded.exit()).isZero();
    assertThat(remote.exit()).as(remote.err()).isZero();
    var fromStore = JSON.readTree(embedded.out()).get("backend");
    var fromServer = JSON.readTree(remote.out()).get("backend");
    assertThat(fromStore.get("mode").asString()).isEqualTo("embedded");
    assertThat(fromServer.get("mode").asString()).isEqualTo("remote");
    for (var shared : List.of("build", "persistence")) {
      assertThat(fromStore.get("reported").has(shared)).as(shared).isTrue();
      assertThat(fromServer.get("reported").has(shared)).as(shared).isTrue();
    }
    // Read from the running server, not from the CLI's settings: these are server-only switches.
    assertThat(fromServer.get("reported").has("retrieval")).isTrue();
    assertThat(fromServer.get("reported").get("persistence").asString()).isEqualTo("off");
  }

  @Test
  void theRemoteBackendWithoutTheServersTokenIsRefusedAndToldWhy() {
    var out = new ByteArrayOutputStream();
    var err = new ByteArrayOutputStream();
    int exit;
    try (var outStream = new PrintStream(out, true, StandardCharsets.UTF_8);
        var errStream = new PrintStream(err, true, StandardCharsets.UTF_8)) {
      var env =
          new CliEnvironment(
              Map.of("MEMORY_HOME", remoteHome.toString()),
              remoteHome,
              "jordan",
              outStream,
              errStream);
      exit = MemoryCli.run(env, new String[] {"--server", "http://127.0.0.1:" + port, "config"});
    }
    assertThat(exit).isEqualTo(1);
    assertThat(err.toString(StandardCharsets.UTF_8)).contains("HTTP 401").contains("MEMORY_TOKEN");
  }

  private Run run(Path home, List<String> args) {
    var out = new ByteArrayOutputStream();
    var err = new ByteArrayOutputStream();
    int exit;
    try (var outStream = new PrintStream(out, true, StandardCharsets.UTF_8);
        var errStream = new PrintStream(err, true, StandardCharsets.UTF_8)) {
      // The server's API token (#187) in both modes: the embedded backend ignores it, and a
      // variable only one mode saw would make the two runs differ in more than their backend.
      var env =
          new CliEnvironment(
              Map.of("MEMORY_HOME", home.toString(), "MEMORY_TOKEN", token),
              home,
              "jordan",
              outStream,
              errStream);
      exit = MemoryCli.run(env, args.toArray(String[]::new));
    }
    return new Run(
        exit, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
  }

  private static List<String> prepend(String flag, String value, List<String> args) {
    var all = new ArrayList<String>();
    all.add(flag);
    all.add(value);
    all.addAll(args);
    return all;
  }

  /**
   * Documents compare by shape; text compares exactly, except that a path to either backend is not
   * part of the comparison (human usage and completion text name neither).
   */
  private static void assertSameShape(String label, String embedded, String remote) {
    var a = embedded.strip();
    var b = remote.strip();
    if (a.startsWith("{") && b.startsWith("{")) {
      var linesA = a.lines().toList();
      var linesB = b.lines().toList();
      if (linesA.size() > 1 && linesA.stream().allMatch(l -> l.startsWith("{\"v\""))) {
        // NDJSON: line for line
        assertThat(linesB).as(label).hasSameSizeAs(linesA);
        for (var i = 0; i < linesA.size(); i++) {
          assertThat(shape(JSON.readTree(linesB.get(i))))
              .as(label + " line " + i)
              .isEqualTo(shape(JSON.readTree(linesA.get(i))));
        }
        return;
      }
      assertThat(shape(JSON.readTree(b))).as(label).isEqualTo(shape(JSON.readTree(a)));
    } else {
      assertThat(b).as(label).isEqualTo(a);
    }
  }

  private static Set<String> shape(JsonNode document) {
    var open = new TreeSet<>(OPEN_MAPS);
    if (document.path("kind").asString("").equals("profile")) {
      open.add("settings");
    }
    return shape(document, "", open);
  }

  private static Set<String> shape(JsonNode node, String path, Set<String> open) {
    var paths = new TreeSet<String>();
    paths.add(path + ":" + node.getNodeType());
    if (open.contains(path)) {
      return paths;
    }
    if (node.isObject()) {
      for (var entry : node.properties()) {
        var child = path.isEmpty() ? entry.getKey() : path + "." + entry.getKey();
        // A setting may be null in one mode and a string in the other (store vs server).
        if (entry.getValue().isNull() || isBackendSetting(child)) {
          paths.add(child);
        } else {
          paths.addAll(shape(entry.getValue(), child, open));
        }
      }
    } else if (node.isArray()) {
      for (var item : node) {
        paths.addAll(shape(item, path + "[]", open));
      }
    }
    return paths;
  }

  private static boolean isBackendSetting(String path) {
    return path.equals("settings.store")
        || path.equals("settings.server")
        || path.equals("sources.store")
        || path.equals("sources.server");
  }
}
