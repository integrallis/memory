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

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * #309: a segment erasure through {@code POST /api/v1/admin/erasure} reaches the guarded and the
 * structured sessions. Their operations live in a separate append-only, fsynced journal ({@code
 * structured.log}); after the erasure the erased subject's operations are gone from the journal
 * file itself, not only from what the sessions serve, while another subject of the same tenant
 * keeps its own. The server then reopens over the rewritten journal with both intact.
 */
class StructuredSessionsErasureTest {

  @TempDir Path directory;

  private static final String OWNER = StructuredServerIntegrationTest.OWNER;
  private static final String REVIEWER = StructuredServerIntegrationTest.REVIEWER;
  private static final tools.jackson.databind.ObjectMapper JSON =
      StructuredServerIntegrationTest.JSON;

  /** The server's API token: the erasure route sits behind it, the session routes do not. */
  private static final String API_TOKEN = "api-token-0123456789012345678901234567890";

  /**
   * An account over two subjects of tenant {@code tenant}, so one can be erased beside the other.
   */
  private static Map<String, Object> account(String token, String principal) throws Exception {
    var account =
        new java.util.LinkedHashMap<>(StructuredServerIntegrationTest.account(token, principal));
    account.put("subjects", List.of("subject", "other"));
    return account;
  }

  private Path structuredConfig() throws Exception {
    var path = directory.resolve("structured.json");
    var policy =
        Map.of("writers", List.of("owner"), "resolvers", List.of("reviewer"), "cardinality", "one");
    Files.writeString(
        path,
        JSON.writeValueAsString(
            Map.of(
                "dataDirectory",
                directory.resolve("data").toString(),
                "policies",
                Map.of("address", policy),
                "credentials",
                List.of(account(OWNER, "owner"), account(REVIEWER, "reviewer")))));
    return path;
  }

  private Path guardedConfig() throws Exception {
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
                    Map.of(
                        "db", GuardedServerIntegrationTest.DB,
                        "web", GuardedServerIntegrationTest.WEB)),
                "credentials",
                List.of(account(OWNER, "owner"), account(REVIEWER, "reviewer")))));
    return path;
  }

  private static ConfigurableApplicationContext boot(String kind, Path config) {
    return new SpringApplicationBuilder(
            MemoryServerApplication.class,
            StructuredServerIntegrationTest.DeterministicInference.class)
        .profiles("test")
        .run(
            "--server.port=0",
            "--server.address=127.0.0.1",
            "--memory.server.index=brute",
            "--memory.server.erasure.enabled=true",
            "--memory.server.erasure.shared-secret=correct-horse",
            "--memory.server.token=" + API_TOKEN,
            "--memory.server.structured.enabled=" + kind.equals("structured"),
            "--memory.server.guarded.enabled=" + kind.equals("guarded"),
            "--memory.server." + kind + ".config=" + config);
  }

  private static HttpResponse<String> call(int port, String path, String token, Object body)
      throws Exception {
    var builder =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .timeout(Duration.ofSeconds(15));
    if (token != null) builder.header("Authorization", "Bearer " + token);
    if (body == null) builder.GET();
    else
      builder
          .header("Content-Type", "application/json")
          .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
    return HttpClient.newHttpClient().send(builder.build(), HttpResponse.BodyHandlers.ofString());
  }

  private static void erase(int port, String subject) throws Exception {
    var request =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/admin/erasure"))
            .timeout(Duration.ofSeconds(15))
            .header("Content-Type", "application/json")
            .header("X-Erasure-Credential", "correct-horse")
            .header("Authorization", "Bearer " + API_TOKEN)
            .POST(
                HttpRequest.BodyPublishers.ofString(
                    """
                    {"tenantId":"tenant","subjectId":"%s","requestId":"DSAR-309",\
                    "issuedBy":"dpo@acme","confirmSegment":"tenant/%s","dryRun":false}"""
                        .formatted(subject, subject)));
    var response =
        HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString());
    assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
  }

  /** Runs the erasure purge pass now, which the server otherwise runs at the deadline. */
  private static void purgeNow(ConfigurableApplicationContext app) {
    app.getBean(com.integrallis.memory.facade.Memory.class).erasurePurge().runNow();
  }

  private String journalBytes() throws Exception {
    return Files.readString(
        directory.resolve("data").resolve("structured.log"), StandardCharsets.UTF_8);
  }

  @Test
  void erasureRemovesTheSubjectsStructuredOperationsFromTheJournalFile() throws Exception {
    var config = structuredConfig();
    var base = "/api/v1/structured/tenant/";
    try (var app = boot("structured", config)) {
      int port = StructuredServerIntegrationTest.port(app);
      var oak = StructuredServerIntegrationTest.event("oak", "Oak Lane 4", 0, 0, List.of());
      var elm = StructuredServerIntegrationTest.event("elm", "Elm Road 9", 0, 0, List.of());
      assertThat(call(port, base + "subject/events", OWNER, Map.of("events", List.of(oak))).body())
          .contains("accepted");
      assertThat(call(port, base + "other/events", OWNER, Map.of("events", List.of(elm))).body())
          .contains("accepted");
      assertThat(journalBytes()).contains("Oak Lane 4", "Elm Road 9");

      erase(port, "subject");

      assertThat(call(port, base + "subject/snapshot", OWNER, null).body())
          .doesNotContain("Oak Lane 4");
      assertThat(call(port, base + "other/snapshot", OWNER, null).body()).contains("Elm Road 9");
      // Hidden at once; its bytes leave structured.log in the erasure purge pass (#317).
      assertThat(journalBytes()).contains("Oak Lane 4");
      purgeNow(app);
      assertThat(journalBytes()).doesNotContain("Oak Lane 4").contains("Elm Road 9");
    }
    // The rewritten journal reopens, and the erased subject starts again from nothing.
    try (var app = boot("structured", config)) {
      int port = StructuredServerIntegrationTest.port(app);
      assertThat(call(port, base + "other/snapshot", OWNER, null).body()).contains("Elm Road 9");
      var pine = StructuredServerIntegrationTest.event("pine", "Pine Way 1", 0, 0, List.of());
      assertThat(call(port, base + "subject/events", OWNER, Map.of("events", List.of(pine))).body())
          .contains("accepted");
      assertThat(call(port, base + "subject/snapshot", OWNER, null).body())
          .contains("Pine Way 1")
          .doesNotContain("Oak Lane 4");
    }
  }

  @Test
  void erasureRemovesTheSubjectsGuardedOperationsFromTheJournalFile() throws Exception {
    var config = guardedConfig();
    var base = "/api/v1/guarded-structured/tenant/";
    try (var app = boot("guarded", config)) {
      int port = StructuredServerIntegrationTest.port(app);
      var oak = GuardedServerIntegrationTest.event("oak", "db", "Oakwood", 0, 0, List.of());
      var elm = GuardedServerIntegrationTest.event("elm", "db", "Elmwood", 0, 0, List.of());
      assertThat(call(port, base + "subject/events", OWNER, Map.of("events", List.of(oak))).body())
          .contains("accepted");
      assertThat(call(port, base + "other/events", OWNER, Map.of("events", List.of(elm))).body())
          .contains("accepted");
      assertThat(journalBytes()).contains("Oakwood", "Elmwood");

      erase(port, "subject");

      assertThat(call(port, base + "subject/snapshot", OWNER, null).body())
          .doesNotContain("Oakwood");
      assertThat(call(port, base + "other/snapshot", OWNER, null).body()).contains("Elmwood");
      // Hidden at once; its bytes leave structured.log in the erasure purge pass (#317).
      assertThat(journalBytes()).contains("Oakwood");
      purgeNow(app);
      assertThat(journalBytes()).doesNotContain("Oakwood").contains("Elmwood");
    }
    try (var app = boot("guarded", config)) {
      int port = StructuredServerIntegrationTest.port(app);
      assertThat(call(port, base + "other/snapshot", OWNER, null).body()).contains("Elmwood");
      assertThat(call(port, base + "subject/snapshot", OWNER, null).body())
          .doesNotContain("Oakwood");
    }
  }
}
