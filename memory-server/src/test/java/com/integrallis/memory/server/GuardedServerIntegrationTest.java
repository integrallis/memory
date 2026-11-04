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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.server.guarded.GuardedServerSettings;
import com.integrallis.memory.server.guarded.GuardedSessions;
import com.integrallis.memory.server.structured.StructuredServerSettings;
import com.integrallis.memory.server.structured.StructuredSessions;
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
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import tools.jackson.databind.JsonNode;

class GuardedServerIntegrationTest {
  @TempDir Path directory;
  static final String OWNER = StructuredServerIntegrationTest.OWNER;
  static final String REVIEWER = StructuredServerIntegrationTest.REVIEWER;
  static final tools.jackson.databind.ObjectMapper JSON = StructuredServerIntegrationTest.JSON;
  static final Map<String, String> DB =
      Map.of("entityId", "north", "resourceId", "db", "environment", "prod", "relationId", "owner");
  static final Map<String, String> WEB =
      Map.of(
          "entityId", "north", "resourceId", "web", "environment", "prod", "relationId", "owner");

  static Path config(Path directory) throws Exception {
    var path = directory.resolve("guarded.json");
    var policy =
        Map.of("writers", List.of("owner"), "resolvers", List.of("reviewer"), "cardinality", "one");
    Files.writeString(
        path,
        JSON.writeValueAsString(
            Map.of(
                "dataDirectory",
                directory.resolve("data").toString(),
                "policies",
                Map.of("db", policy, "web", policy),
                "contract",
                Map.of(
                    "version",
                    "cantor-guard-contract-v1",
                    "catalogVersion",
                    "catalog",
                    "epoch",
                    "2026-01-01",
                    "dateAttestors",
                    List.of("owner", "reviewer"),
                    "descriptors",
                    Map.of("db", DB, "web", WEB)),
                "credentials",
                List.of(
                    StructuredServerIntegrationTest.account(OWNER, "owner"),
                    StructuredServerIntegrationTest.account(REVIEWER, "reviewer")))));
    return path;
  }

  static ConfigurableApplicationContext boot(Path config) {
    return new SpringApplicationBuilder(
            MemoryServerApplication.class,
            StructuredServerIntegrationTest.DeterministicInference.class)
        .profiles("test")
        .run(
            "--server.port=0",
            "--server.address=127.0.0.1",
            "--memory.server.index=brute",
            "--memory.server.structured.enabled=false",
            "--memory.server.guarded.enabled=true",
            "--memory.server.guarded.config=" + config);
  }

  static int port(ConfigurableApplicationContext app) {
    return StructuredServerIntegrationTest.port(app);
  }

  static Map<String, Object> event(
      String id, String key, String value, long recorded, long valid, List<String> prior) {
    var event = StructuredServerIntegrationTest.event(id, value, recorded, valid, prior);
    event.put("key", key);
    event.put("text", "Owner " + value);
    event.put(
        "temporal_basis",
        Map.of(
            "valid_from",
            Map.of("kind", "writer_attested"),
            "valid_to",
            Map.of("kind", "open_end")));
    return event;
  }

  static Map<String, Object> query(long valid, long known) {
    return Map.of(
        "question",
        "Who owns the website?",
        "validAt",
        valid,
        "knownAt",
        known,
        "k",
        1,
        "candidateLimit",
        1,
        "mode",
        "alias");
  }

  static HttpResponse<String> call(int port, String path, String token, Object body)
      throws Exception {
    var request =
        HttpRequest.newBuilder(
                URI.create("http://127.0.0.1:" + port + "/api/v1/guarded-structured/" + path))
            .timeout(Duration.ofSeconds(15));
    if (token != null) request.header("Authorization", "Bearer " + token);
    if (body == null) request.GET();
    else
      request
          .header("Content-Type", "application/json")
          .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
    return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString());
  }

  static JsonNode retrieve(int port, long valid, long known) throws Exception {
    var response =
        call(
            port,
            "tenant/subject/retrieve",
            OWNER,
            Map.of("query", query(valid, known), "catalogVersion", "catalog", "resource", DB));
    assertThat(response.statusCode()).isEqualTo(200);
    return JSON.readTree(response.body()).path("data");
  }

  @Test
  void authenticatedHttpGuardsDatesAndResourceScopeAndRetainsExactReplayAcrossReopen()
      throws Exception {
    var file = config(directory);
    String snapshot;
    try (var app = boot(file)) {
      int port = port(app);
      assertThat(call(port, "tenant/subject/snapshot", null, null).statusCode()).isEqualTo(401);
      assertThat(call(port, "other/subject/snapshot", OWNER, null).statusCode()).isEqualTo(403);
      assertThat(call(port, "tenant/other/snapshot", OWNER, null).statusCode()).isEqualTo(403);
      var forged = event("forged", "db", "Oak", 0, 0, List.of());
      forged.put("source", "reviewer");
      assertThat(
              call(port, "tenant/subject/events", OWNER, Map.of("events", List.of(forged)))
                  .statusCode())
          .isEqualTo(403);
      var old = event("old", "db", "Oak", 0, 0, List.of());
      var web = event("website", "web", "Maple", 0, 0, List.of());
      var update = event("new", "db", "Pine", 10, 5, List.of("old"));
      assertThat(
              call(
                      port,
                      "tenant/subject/events",
                      OWNER,
                      Map.of("events", List.of(old, web, update)))
                  .body())
          .contains("accepted");
      assertThat(retrieve(port, 8, 9).path("hits").toString()).isEqualTo("[\"old\"]");
      assertThat(retrieve(port, 8, 11).path("hits").toString()).isEqualTo("[\"new\"]");
      assertThat(retrieve(port, 8, 11).toString())
          .doesNotContain("website", "Maple", "Owner Oak", "audit_evidence");
      var pending = event("pending", "db", "Elm", 12, 40, List.of("new"));
      pending.remove("temporal_basis");
      assertThat(
              call(port, "tenant/subject/events", OWNER, Map.of("events", List.of(pending))).body())
          .contains("pending");
      assertThat(retrieve(port, 8, 13).path("status").asString()).isEqualTo("needs_review");
      assertThat(retrieve(port, 8, 13).toString())
          .doesNotContain("Owner Elm", "Owner Pine", "Owner Oak", "pending_evidence");
      assertThat(call(port, "tenant/subject/snapshot", OWNER, null).body())
          .contains("Owner Elm", "Owner Pine", "Owner Oak");
      var resolution = event("dismiss", "db", "unused", 14, 0, List.of());
      resolution.put("source", "reviewer");
      resolution.put("pending_ids", List.of("pending"));
      resolution.put("replacement_ids", List.of());
      resolution.put("decision", "dismiss");
      resolution.remove("temporal_basis");
      assertThat(
              call(
                      port,
                      "tenant/subject/resolutions",
                      REVIEWER,
                      Map.of("resolutions", List.of(resolution)))
                  .body())
          .contains("rejected");
      assertThat(retrieve(port, 8, 15).path("status").asString()).isEqualTo("needs_review");
      resolution.put("id", "dismiss-supported");
      resolution.put("temporal_basis", old.get("temporal_basis"));
      assertThat(
              call(
                      port,
                      "tenant/subject/resolutions",
                      REVIEWER,
                      Map.of("resolutions", List.of(resolution)))
                  .body())
          .contains("accepted");
      assertThat(retrieve(port, 8, 15).path("hits").toString()).isEqualTo("[\"new\"]");
      assertThat(call(port, "tenant/subject/events", OWNER, Map.of("events", List.of(old))).body())
          .contains("\"replayed\":true");
      snapshot =
          JSON.readTree(call(port, "tenant/subject/snapshot", OWNER, null).body())
              .path("data")
              .toString();
      old.put("value", "changed");
      assertThat(
              call(port, "tenant/subject/events", OWNER, Map.of("events", List.of(old)))
                  .statusCode())
          .isEqualTo(400);
      assertThat(
              call(port, "tenant/subject/events", OWNER, Map.of("events", List.of())).statusCode())
          .isEqualTo(400);
    }
    try (var app = boot(file)) {
      assertThat(
              JSON.readTree(call(port(app), "tenant/subject/snapshot", OWNER, null).body())
                  .path("data")
                  .toString())
          .isEqualTo(snapshot);
      assertThat(retrieve(port(app), 8, 15).path("hits").toString()).isEqualTo("[\"new\"]");
    }
  }

  @Test
  void registeredToolsBindResourceBeforeInvocationAndRejectRebindingArguments() throws Exception {
    try (var app = boot(config(directory))) {
      int port = port(app);
      String base = "tenant/subject/bindings/db/tools";
      assertThat(call(port, base, OWNER, null).body())
          .contains("cantor_guarded_ingest", "cantor_guarded_retrieve");
      assertThat(
              call(
                      port,
                      base + "/cantor_guarded_ingest",
                      OWNER,
                      Map.of(
                          "events",
                          List.of(
                              event("db-1", "db", "Oak", 0, 0, List.of()),
                              event("web-1", "web", "Pine", 0, 0, List.of()))))
                  .statusCode())
          .isEqualTo(200);
      var result =
          call(port, base + "/cantor_guarded_retrieve", OWNER, Map.of("query", query(1, 1)));
      assertThat(JSON.readTree(result.body()).path("data").path("hits").toString())
          .isEqualTo("[\"db-1\"]");
      var forged = new LinkedHashMap<>(query(1, 1));
      forged.put("resource", WEB);
      assertThat(
              call(port, base + "/cantor_guarded_retrieve", OWNER, Map.of("query", forged))
                  .statusCode())
          .isEqualTo(400);
      assertThat(call(port, base, OWNER, null).body()).doesNotContain("cantor_guarded_snapshot");
      assertThat(call(port, base + "/cantor_guarded_snapshot", OWNER, Map.of()).statusCode())
          .isEqualTo(404);
      assertThat(call(port, "tenant/subject/snapshot", OWNER, null).body()).contains("web-1");
      assertThat(call(port, base + "/missing", OWNER, Map.of()).statusCode()).isEqualTo(404);
      assertThat(call(port, "tenant/subject/bindings/missing/tools", OWNER, null).statusCode())
          .isEqualTo(404);
      assertThat(call(port, base, null, null).statusCode()).isEqualTo(401);
      var body =
          new LinkedHashMap<String, Object>(
              Map.of("query", query(1, 1), "catalogVersion", "catalog", "resource", DB));
      body.put("extra", true);
      assertThat(call(port, "tenant/subject/retrieve", OWNER, body).statusCode()).isEqualTo(400);
    }
  }

  @Test
  void guardedRoutesAreAbsentUnlessExplicitlyEnabled() throws Exception {
    try (var app =
        new SpringApplicationBuilder(
                MemoryServerApplication.class,
                StructuredServerIntegrationTest.DeterministicInference.class)
            .profiles("test")
            .run("--server.port=0", "--server.address=127.0.0.1", "--memory.server.index=brute")) {
      // #187: with the feature off its prefix is an ordinary path, behind the server's token. A
      // guarded credential is not that token; the server's own token finds no route.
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
    }
  }

  @Test
  void deploymentRejectsLegacyJournalsChangedContractsAndConcurrentOwners() throws Exception {
    var settings = JSON.readValue(Files.readString(config(directory)), GuardedServerSettings.class);
    var legacy =
        new StructuredServerSettings(
            settings.dataDirectory(), settings.policies(), settings.credentials());
    try (var sessions = new GuardedSessions(settings, text -> new float[] {1, 0})) {
      assertThatThrownBy(() -> new GuardedSessions(settings, text -> new float[] {1, 0}))
          .isInstanceOf(IllegalStateException.class);
      assertThatThrownBy(
              () ->
                  sessions.session(
                      Principal.agent("owner", "other", "subject"), "tenant", "subject"))
          .isInstanceOf(SecurityException.class);
    }
    assertThatThrownBy(() -> new StructuredSessions(legacy, text -> new float[] {1, 0}))
        .isInstanceOf(IllegalStateException.class);
    var changed =
        new com.integrallis.memory.api.temporal.StructuredGuardContract(
            settings.contract().version(),
            "changed",
            settings.contract().epoch(),
            settings.contract().dateAttestors(),
            settings.contract().descriptors());
    assertThatThrownBy(
            () ->
                new GuardedSessions(
                    new GuardedServerSettings(
                        settings.dataDirectory(),
                        settings.policies(),
                        changed,
                        settings.credentials()),
                    text -> new float[] {1, 0}))
        .isInstanceOf(IllegalStateException.class);
    try (var restored = new GuardedSessions(settings, text -> new float[] {1, 0})) {
      restored.storageFailure();
      assertThatThrownBy(
              () ->
                  restored.session(
                      Principal.agent("owner", "tenant", "subject"), "tenant", "subject"))
          .isInstanceOf(IllegalStateException.class);
    }
    Path legacyPath = directory.resolve("legacy");
    try (var ignored =
        new StructuredSessions(
            new StructuredServerSettings(
                legacyPath.toString(), settings.policies(), settings.credentials()),
            text -> new float[] {1, 0})) {
      assertThat(Files.exists(legacyPath.resolve("structured.log"))).isTrue();
    }
    assertThatThrownBy(
            () ->
                new GuardedSessions(
                    new GuardedServerSettings(
                        legacyPath.toString(),
                        settings.policies(),
                        settings.contract(),
                        settings.credentials()),
                    text -> new float[] {1, 0}))
        .isInstanceOf(IllegalStateException.class);
  }

  public static class ProcessMain {
    public static void main(String[] args) throws Exception {
      try (var app = boot(Path.of(args[0]))) {
        // Written aside and moved into place: the parent polls for the file's existence, and a
        // plain write creates it empty before the port lands, which the parent then read as ""
        // (NumberFormatException under load, 2026-11-03).
        var ready = Path.of(args[1]);
        var partial = ready.resolveSibling(ready.getFileName() + ".partial");
        Files.writeString(partial, Integer.toString(port(app)));
        Files.move(partial, ready, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        new java.util.concurrent.CountDownLatch(1).await();
      }
    }
  }

  Process start(Path config, Path ready, Path log) throws Exception {
    return new ProcessBuilder(command(config, ready))
        .redirectErrorStream(true)
        .redirectOutput(log.toFile())
        .start();
  }

  static List<String> command(Path config, Path ready) {
    return List.of(
        Path.of(System.getProperty("java.home"), "bin", "java").toString(),
        "--add-modules=jdk.incubator.vector",
        "-cp",
        System.getProperty("structured.test.classpath"),
        ProcessMain.class.getName(),
        config.toString(),
        ready.toString());
  }

  static void captureProcess(
      Process process, Path config, Path ready, Path log, String label, boolean forced)
      throws Exception {
    var output = Path.of("build", "guarded-integration");
    Files.createDirectories(output);
    Files.copy(
        log, output.resolve(label + ".log"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    var journal =
        Path.of(
            JSON.readTree(Files.readString(config)).path("dataDirectory").asString(),
            "structured.log");
    String journalHash =
        java.util.HexFormat.of()
            .formatHex(
                java.security.MessageDigest.getInstance("SHA-256")
                    .digest(Files.readAllBytes(journal)));
    Files.writeString(
        output.resolve(label + ".json"),
        JSON.writeValueAsString(
            Map.of(
                "argv",
                command(config, ready),
                "pid",
                process.pid(),
                "exit_code",
                process.exitValue(),
                "alive",
                process.isAlive(),
                "forced_termination",
                forced,
                "java_version",
                System.getProperty("java.version"),
                "journal_sha256",
                journalHash,
                "journal_bytes",
                Files.size(journal),
                "observed_at",
                java.time.Instant.now().toString())));
  }

  int await(Process process, Path ready) throws Exception {
    long deadline = System.nanoTime() + Duration.ofSeconds(40).toNanos();
    while (!Files.exists(ready) && process.isAlive() && System.nanoTime() < deadline)
      Thread.sleep(100);
    assertThat(process.isAlive()).isTrue();
    assertThat(Files.exists(ready)).isTrue();
    return Integer.parseInt(Files.readString(ready));
  }

  @Test
  void acknowledgedGuardedStateSurvivesForcedProcessExitAndStrictReopen() throws Exception {
    var config = config(directory);
    var ready = directory.resolve("ready-1");
    Process first = start(config, ready, directory.resolve("process-1.log"));
    String snapshot;
    try {
      int port = await(first, ready);
      assertThat(
              call(
                      port,
                      "tenant/subject/events",
                      OWNER,
                      Map.of("events", List.of(event("durable", "db", "Oak", 0, 0, List.of()))))
                  .statusCode())
          .isEqualTo(200);
      snapshot =
          JSON.readTree(call(port, "tenant/subject/snapshot", OWNER, null).body())
              .path("data")
              .toString();
    } finally {
      first.destroyForcibly();
      assertThat(first.waitFor(15, TimeUnit.SECONDS)).isTrue();
      captureProcess(first, config, ready, directory.resolve("process-1.log"), "process-1", true);
    }
    var ready2 = directory.resolve("ready-2");
    Process second = start(config, ready2, directory.resolve("process-2.log"));
    try {
      int port = await(second, ready2);
      assertThat(
              JSON.readTree(call(port, "tenant/subject/snapshot", OWNER, null).body()).path("data"))
          .isEqualTo(JSON.readTree(snapshot));
      assertThat(retrieve(port, 1, 1).path("hits").toString()).isEqualTo("[\"durable\"]");
      Files.writeString(Path.of("build", "guarded-integration", "snapshot.json"), snapshot);
      Files.writeString(
          Path.of("build", "guarded-integration", "restart-result.json"),
          JSON.writeValueAsString(
              Map.of(
                  "canonical_snapshot_equal",
                  true,
                  "restored_hits",
                  List.of("durable"),
                  "comparison",
                  "parsed JSON data; object order is not meaningful")));
    } finally {
      second.destroy();
      if (!second.waitFor(15, TimeUnit.SECONDS)) {
        second.destroyForcibly();
        second.waitFor();
      }
      captureProcess(
          second, config, ready2, directory.resolve("process-2.log"), "process-2", false);
    }
  }
}
