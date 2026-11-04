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
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import tools.jackson.databind.ObjectMapper;

class StructuredServerIntegrationTest {
  static final String OWNER = "owner-token-012345678901234567890123456789";
  static final String REVIEWER = "reviewer-token-012345678901234567890123456";
  static final ObjectMapper JSON = new ObjectMapper();
  @TempDir Path directory;

  @TestConfiguration
  public static class DeterministicInference {
    @Bean
    Embedder embedder() {
      return new Embedder() {
        @Override
        public float[] embed(String text) {
          return new float[] {1, 0};
        }

        @Override
        public int dimension() {
          return 2;
        }
      };
    }
  }

  static ConfigurableApplicationContext boot(Path config) {
    return new SpringApplicationBuilder(MemoryServerApplication.class, DeterministicInference.class)
        .profiles("test")
        .run(
            "--server.port=0",
            "--server.address=127.0.0.1",
            "--memory.server.index=brute",
            "--memory.server.structured.enabled=true",
            "--memory.server.structured.config=" + config);
  }

  static Path config(Path directory) throws Exception {
    var path = directory.resolve("structured.json");
    var policies =
        Map.of(
            "address",
            Map.of(
                "writers",
                List.of("owner"),
                "resolvers",
                List.of("reviewer"),
                "cardinality",
                "one"));
    var accounts = List.of(account(OWNER, "owner"), account(REVIEWER, "reviewer"));
    Files.writeString(
        path,
        JSON.writeValueAsString(
            Map.of(
                "dataDirectory",
                directory.resolve("data").toString(),
                "policies",
                policies,
                "credentials",
                accounts)));
    return path;
  }

  static Map<String, Object> account(String token, String principal) throws Exception {
    var hash =
        java.util.HexFormat.of()
            .formatHex(
                java.security.MessageDigest.getInstance("SHA-256")
                    .digest(token.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    return Map.of(
        "tokenSha256",
        hash,
        "principalId",
        principal,
        "tenantId",
        "tenant",
        "subjects",
        List.of("subject"));
  }

  static Map<String, Object> event(
      String id, String value, long recorded, long valid, List<String> supersedes) {
    var event = new LinkedHashMap<String, Object>();
    event.put("id", id);
    event.put("source", "owner");
    event.put("text", "Delivery address: " + value);
    event.put("key", "address");
    event.put("value", value);
    event.put("recorded_at", recorded);
    event.put("valid_from", valid);
    event.put("valid_to", null);
    event.put("metadata_status", "verified");
    event.put("supersedes", supersedes);
    return event;
  }

  static HttpResponse<String> call(int port, String path, String token, Object body)
      throws Exception {
    var builder =
        HttpRequest.newBuilder(
                URI.create("http://127.0.0.1:" + port + "/api/v1/structured/" + path))
            .timeout(Duration.ofSeconds(15));
    if (token != null) builder.header("Authorization", "Bearer " + token);
    if (body == null) builder.GET();
    else
      builder
          .header("Content-Type", "application/json")
          .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
    return HttpClient.newHttpClient().send(builder.build(), HttpResponse.BodyHandlers.ofString());
  }

  static int port(ConfigurableApplicationContext context) {
    return ((WebServerApplicationContext) context).getWebServer().getPort();
  }

  static tools.jackson.databind.JsonNode query(int port, long valid, long known) throws Exception {
    var response =
        call(
            port,
            "tenant/subject/retrieve",
            OWNER,
            Map.of(
                "question",
                "Delivery address?",
                "validAt",
                valid,
                "knownAt",
                known,
                "k",
                3,
                "candidateLimit",
                6,
                "mode",
                "alias"));
    assertThat(response.statusCode()).isEqualTo(200);
    return JSON.readTree(response.body()).path("data");
  }

  @Test
  void realHttpLifecycleEnforcesIdentityAndReopensPersistedHistory() throws Exception {
    var config = config(directory);
    String snapshot;
    try (var app = boot(config)) {
      int port = port(app);
      assertThat(call(port, "tenant/subject/snapshot", null, null).statusCode()).isEqualTo(401);
      assertThat(
              call(port, "tenant/subject/snapshot", "wrong-token-012345678901234567890123456", null)
                  .statusCode())
          .isEqualTo(401);
      assertThat(call(port, "other/subject/snapshot", OWNER, null).statusCode()).isEqualTo(403);
      assertThat(call(port, "tenant/another/snapshot", OWNER, null).statusCode()).isEqualTo(403);
      var forged = event("forged", "Oak", 0, 0, List.of());
      forged.put("source", "reviewer");
      assertThat(
              call(port, "tenant/subject/events", OWNER, Map.of("events", List.of(forged)))
                  .statusCode())
          .isEqualTo(403);
      var old = event("old", "Oak", 0, 0, List.of());
      var update = event("new", "Pine", 20, 10, List.of("old"));
      assertThat(
              call(port, "tenant/subject/events", OWNER, Map.of("events", List.of(old, update)))
                  .body())
          .contains("accepted");
      assertThat(query(port, 15, 5).path("hits").toString()).isEqualTo("[\"old\"]");
      assertThat(query(port, 15, 25).path("hits").toString()).isEqualTo("[\"new\"]");
      assertThat(query(port, 5, 25).path("hits").toString()).isEqualTo("[\"old\"]");
      var pending = event("pending", "Elm", 30, 15, List.of("new"));
      pending.put("key", null);
      assertThat(
              call(port, "tenant/subject/events", OWNER, Map.of("events", List.of(pending))).body())
          .contains("pending");
      assertThat(query(port, 20, 31).path("review").toString()).contains("needs_review");
      var resolution =
          Map.<String, Object>of(
              "id",
              "dismiss",
              "key",
              "address",
              "source",
              "reviewer",
              "recorded_at",
              40,
              "valid_from",
              15,
              "valid_to",
              50,
              "pending_ids",
              List.of("pending"),
              "decision",
              "dismiss",
              "replacement_ids",
              List.of());
      assertThat(
              call(
                      port,
                      "tenant/subject/resolutions",
                      REVIEWER,
                      Map.of("resolutions", List.of(resolution)))
                  .body())
          .contains("accepted");
      assertThat(query(port, 20, 45).path("hits").toString()).isEqualTo("[\"new\"]");
      assertThat(query(port, 20, 45).path("review").isEmpty()).isTrue();
      assertThat(query(port, 20, 35).path("review").toString()).contains("needs_review");
      assertThat(query(port, 55, 60).path("review").toString()).contains("needs_review");
      snapshot =
          JSON.readTree(call(port, "tenant/subject/snapshot", OWNER, null).body())
              .path("data")
              .toString();
      assertThat(call(port, "tenant/subject/events", OWNER, Map.of("events", List.of(old))).body())
          .contains("\"replayed\":true");
    }
    try (var reopened = boot(config)) {
      var restored =
          JSON.readTree(call(port(reopened), "tenant/subject/snapshot", OWNER, null).body())
              .path("data")
              .toString();
      assertThat(restored).isEqualTo(snapshot);
      assertThat(query(port(reopened), 20, 45).path("hits").toString()).isEqualTo("[\"new\"]");
    }
  }

  @Test
  void mcpToolDefinitionsAndHttpDispatchUseTheSameAuthenticatedState() throws Exception {
    try (var app = boot(config(directory))) {
      int port = port(app);
      assertThat(call(port, "tenant/subject/tools", OWNER, null).body())
          .contains("cantor_ingest", "cantor_resolve", "cantor_retrieve", "cantor_snapshot");
      var response =
          call(
              port,
              "tenant/subject/tools/cantor_ingest",
              OWNER,
              Map.of("events", List.of(event("tool", "Cedar", 0, 0, List.of()))));
      assertThat(response.statusCode()).isEqualTo(200);
      assertThat(response.body()).contains("accepted");
      assertThat(query(port, 1, 1).path("hits").toString()).isEqualTo("[\"tool\"]");
      assertThat(call(port, "tenant/subject/tools/cantor_snapshot", OWNER, Map.of()).body())
          .contains("Cedar");
      assertThat(call(port, "tenant/subject/tools/cantor_snapshot", null, Map.of()).statusCode())
          .isEqualTo(401);
      assertThat(call(port, "tenant/other/tools/cantor_snapshot", OWNER, Map.of()).statusCode())
          .isEqualTo(403);
      assertThat(call(port, "tenant/subject/tools/unknown", OWNER, Map.of()).statusCode())
          .isEqualTo(404);
      assertThat(
              call(
                      port,
                      "tenant/subject/retrieve",
                      OWNER,
                      Map.of(
                          "question",
                          "?",
                          "validAt",
                          0,
                          "knownAt",
                          0,
                          "k",
                          0,
                          "candidateLimit",
                          6,
                          "mode",
                          "alias"))
                  .statusCode())
          .isEqualTo(400);
    }
  }

  /** A separate JVM gives the storage restart check a real process boundary. */
  public static class ProcessMain {
    public static void main(String[] args) throws Exception {
      var context = boot(Path.of(args[0]));
      Files.writeString(Path.of(args[1]), Integer.toString(port(context)));
      new java.util.concurrent.CountDownLatch(1).await();
    }
  }

  private static Process process(Path config, Path ready, Path log) throws Exception {
    return new ProcessBuilder(
            Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            "--add-modules=jdk.incubator.vector",
            "-XX:ActiveProcessorCount=2",
            "-Xmx512m",
            "-cp",
            System.getProperty("structured.test.classpath"),
            ProcessMain.class.getName(),
            config.toString(),
            ready.toString())
        .redirectErrorStream(true)
        .redirectOutput(log.toFile())
        .start();
  }

  private static int ready(Process process, Path ready, Path log) throws Exception {
    long deadline = System.nanoTime() + Duration.ofSeconds(45).toNanos();
    // The child creates the file before writing the port; wait for a complete non-blank value.
    while ((!Files.exists(ready) || Files.readString(ready).isBlank())
        && process.isAlive()
        && System.nanoTime() < deadline) Thread.sleep(50);
    assertThat(Files.exists(ready) && !Files.readString(ready).isBlank())
        .withFailMessage("Child did not become ready: %s", Files.readString(log))
        .isTrue();
    return Integer.parseInt(Files.readString(ready).strip());
  }

  @Test
  void acknowledgedWritesSurviveHardProcessExitAndRestoreIntoANewDirectory() throws Exception {
    var config = config(directory);
    var ready = directory.resolve("ready-1");
    var log = directory.resolve("process-1.log");
    Process first = process(config, ready, log);
    String before;
    try {
      int port = ready(first, ready, log);
      var event = event("persistent", "Birch", 0, 0, List.of());
      var response = call(port, "tenant/subject/events", OWNER, Map.of("events", List.of(event)));
      assertThat(response.statusCode()).isEqualTo(200);
      assertThat(response.body()).contains("accepted");
      before =
          JSON.readTree(call(port, "tenant/subject/snapshot", OWNER, null).body())
              .path("data")
              .toString();
      var settings =
          JSON.readValue(
              Files.readString(config),
              com.integrallis.memory.server.structured.StructuredServerSettings.class);
      org.assertj.core.api.Assertions.assertThatThrownBy(
              () ->
                  new com.integrallis.memory.server.structured.StructuredSessions(
                      settings, text -> new float[] {1, 0}))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("Another process");
      first.destroyForcibly();
      assertThat(first.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
      assertThat(first.exitValue()).isNotZero();
    } finally {
      if (first.isAlive()) {
        first.destroyForcibly();
        first.waitFor(10, java.util.concurrent.TimeUnit.SECONDS);
      }
    }
    var ready2 = directory.resolve("ready-2");
    var log2 = directory.resolve("process-2.log");
    Process second = process(config, ready2, log2);
    try {
      int port = ready(second, ready2, log2);
      assertThat(second.pid()).isNotEqualTo(first.pid());
      assertThat(
              JSON.readTree(call(port, "tenant/subject/snapshot", OWNER, null).body())
                  .path("data")
                  .toString())
          .isEqualTo(before);
      assertThat(query(port, 1, 1).path("hits").toString()).isEqualTo("[\"persistent\"]");
      assertThat(
              call(
                      port,
                      "tenant/subject/events",
                      OWNER,
                      Map.of("events", List.of(event("persistent", "Birch", 0, 0, List.of()))))
                  .body())
          .contains("\"replayed\":true");
    } finally {
      second.destroy();
      if (!second.waitFor(15, java.util.concurrent.TimeUnit.SECONDS)) {
        second.destroyForcibly();
        second.waitFor(10, java.util.concurrent.TimeUnit.SECONDS);
      }
      assertThat(second.isAlive()).isFalse();
    }
    var restored = directory.resolve("restored");
    Files.createDirectory(restored);
    var restoreConfig = config(restored);
    Files.createDirectory(restored.resolve("data"));
    Files.copy(directory.resolve("data/structured.log"), restored.resolve("data/structured.log"));
    try (var app = boot(restoreConfig)) {
      assertThat(
              JSON.readTree(call(port(app), "tenant/subject/snapshot", OWNER, null).body())
                  .path("data")
                  .toString())
          .isEqualTo(before);
    }
    Path evidence = Path.of("build", "structured-integration");
    Files.createDirectories(evidence);
    Files.copy(
        log,
        evidence.resolve("writer-process.log"),
        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    Files.copy(
        log2,
        evidence.resolve("reopened-process.log"),
        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    Files.writeString(
        evidence.resolve("process-recovery.json"),
        JSON.writeValueAsString(
            Map.of(
                "writer_pid",
                first.pid(),
                "reopened_pid",
                second.pid(),
                "writer_exit_code",
                first.exitValue(),
                "reopened_exit_code",
                second.exitValue(),
                "hard_exit_after_http_ack",
                true,
                "snapshot_exact_after_restart",
                true,
                "snapshot_exact_after_offline_restore",
                true,
                "explicit_exact_retry_replayed",
                true,
                "concurrent_process_refused",
                true,
                "model_calls",
                0)));
  }

  @Test
  void invalidBatchesCannotPartiallyCommitAndIdentityConflictsAreVisible() throws Exception {
    try (var app = boot(config(directory))) {
      int port = port(app);
      var malformed = event("bad", "Pine", 0, 0, List.of());
      malformed.remove("id");
      assertThat(
              call(
                      port,
                      "tenant/subject/events",
                      OWNER,
                      Map.of("events", List.of(event("new", "Oak", 0, 0, List.of()), malformed)))
                  .statusCode())
          .isEqualTo(400);
      assertThat(
              JSON.readTree(call(port, "tenant/subject/snapshot", OWNER, null).body())
                  .path("data")
                  .path("operations")
                  .isEmpty())
          .isTrue();
      assertThat(
              call(
                      port,
                      "tenant/subject/events",
                      OWNER,
                      Map.of("events", List.of(event("new", "Oak", 0, 0, List.of()))))
                  .statusCode())
          .isEqualTo(200);
      assertThat(
              call(
                      port,
                      "tenant/subject/events",
                      OWNER,
                      Map.of("events", List.of(event("new", "Pine", 0, 0, List.of()))))
                  .statusCode())
          .isEqualTo(400);
      assertThat(query(port, 1, 1).path("hits").toString()).isEqualTo("[\"new\"]");
      var invalidDate =
          Map.<String, Object>of(
              "question",
              "?",
              "validAt",
              1.5,
              "knownAt",
              0,
              "k",
              1,
              "candidateLimit",
              6,
              "mode",
              "alias");
      assertThat(call(port, "tenant/subject/retrieve", OWNER, invalidDate).statusCode())
          .isEqualTo(400);
    }
  }

  @Test
  void disabledFeatureExposesNoStructuredRoutesOrStorage() throws Exception {
    try (var app =
        new SpringApplicationBuilder(MemoryServerApplication.class, DeterministicInference.class)
            .profiles("test")
            .run(
                "--server.port=0",
                "--server.address=127.0.0.1",
                "--memory.server.index=brute",
                "--memory.server.structured.enabled=false")) {
      // #187: with the feature off its prefix is an ordinary path, behind the server's token. A
      // structured credential is not that token; the server's own token finds no route.
      assertThat(call(port(app), "tenant/subject/snapshot", OWNER, null).statusCode())
          .isEqualTo(401);
      assertThat(
              call(
                      port(app),
                      "tenant/subject/snapshot",
                      app.getEnvironment().getRequiredProperty("memory.server.token"),
                      null)
                  .statusCode())
          .isEqualTo(404);
      assertThat(
              app.getBeansOfType(com.integrallis.memory.server.structured.StructuredSessions.class))
          .isEmpty();
    }
  }
}
