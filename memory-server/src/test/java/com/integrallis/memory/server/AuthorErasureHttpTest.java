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

import static com.integrallis.memory.server.CredentialIdentityHttpTest.entry;
import static com.integrallis.memory.server.CredentialIdentityHttpTest.fields;
import static com.integrallis.memory.server.CredentialIdentityHttpTest.write;
import static com.integrallis.memory.server.ScopeAndActingForHttpTest.body;
import static com.integrallis.memory.server.ScopeAndActingForHttpTest.data;
import static com.integrallis.memory.server.ScopeAndActingForHttpTest.send;
import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.server.CredentialIdentityHttpTest.Entry;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

/** #460 S9: record erasure must preserve the rest of a shared partition, including on restart. */
class AuthorErasureHttpTest {

  private static final String ERASED = "Willowglass731 has a private appointment at Copperwing628";
  private static final String DECISION = "The team chose Cedarbridge491 for the invoice cutover";
  private static final String OTHER = "Tom grows lavender at Silvermeadow852";
  private static final String OUTSIDE = "Dana maintains the Orchidharbor394 deployment checklist";
  private static final String NEW = "Dana owns the Juniperharbor173 follow-up after offboarding";
  private static final String SECRET = "author-erasure-test-credential";
  private static final String CHANNEL = "ch-offboarding";
  private static final Entry DANA =
      entry(
          "s9Dana000001",
          "dana",
          "user",
          Map.of("tenants", List.of("acme"), "authorities", List.of("HUMAN")));
  private static final Entry TOM =
      entry(
          "s9Tom0000001",
          "tom",
          "user",
          Map.of("tenants", List.of("acme"), "authorities", List.of("HUMAN")));
  private static final Entry CONNECTOR =
      entry(
          "s9Slack00001",
          "slack-connector",
          "service",
          Map.of(
              "tenants", List.of("acme"),
              "partitions", List.of("ch-*"),
              "actsFor", List.of("dana", "tom"),
              "capabilities", List.of("membership:admin", "erasure"),
              "sources", List.of("slack"),
              "authorities", List.of("HUMAN")));

  @TempDir Path directory;

  private Path dataDirectory() {
    return directory.resolve("data");
  }

  @org.springframework.boot.test.context.TestConfiguration
  static class VerbatimSummaries {
    @org.springframework.context.annotation.Bean
    com.integrallis.memory.api.inference.Summarizer summarizer() {
      return (texts, instruction) -> String.join("\n", texts);
    }
  }

  private ConfigurableApplicationContext boot(Path credentials) {
    return boot(credentials, false);
  }

  private ConfigurableApplicationContext boot(Path credentials, boolean consolidate) {
    return boot(credentials, consolidate, false);
  }

  private ConfigurableApplicationContext boot(
      Path credentials, boolean consolidate, boolean compact) {
    return new SpringApplicationBuilder(
            MemoryServerApplication.class,
            ErasureLeavesNoBytesOnDiskTest.SpreadEmbedder.class,
            VerbatimSummaries.class)
        .profiles("test")
        .run(
            "--server.port=0",
            "--server.address=127.0.0.1",
            "--memory.server.auth=principals",
            "--memory.server.principals.file=" + credentials,
            "--memory.server.token=",
            "--memory.server.index=vectors",
            "--memory.server.data-dir=" + dataDirectory(),
            "--memory.server.audit.journal=" + dataDirectory().resolve("journal.ndjson"),
            "--memory.server.facts.enabled=false",
            "--memory.server.sessions.max-tokens=" + (compact ? 1 : 8000),
            "--memory.server.sessions.keep-recent=" + (compact ? 2 : 4),
            "--memory.server.consolidation.enabled=" + consolidate,
            "--memory.server.consolidation.section-size=2",
            "--memory.server.consolidation.arc-size=2",
            "--memory.server.types.verticals=src/main/resources/examples/agent-types.tsv",
            "--memory.server.erasure.enabled=true",
            "--memory.server.erasure.shared-secret=" + SECRET,
            "--memory.server.erasure.purge-window=PT1H",
            "--memory.server.erasure.purge-margin=PT0S");
  }

  private static void ok(HttpResponse<String> response, int status) {
    assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
  }

  private static void members(ConfigurableApplicationContext app, String channel) throws Exception {
    ok(
        send(
            app,
            "PUT",
            "/api/v1/partitions/" + channel + "/members",
            body(
                "namespace", "acme",
                "kind", "SHARED",
                "entries", Map.of("dana", "MEMBER", "tom", "MEMBER", "slack-connector", "MEMBER")),
            CONNECTOR.token()),
        200);
  }

  private static void remember(
      ConfigurableApplicationContext app, String channel, String author, String type, String text)
      throws Exception {
    var response =
        send(
            app,
            "POST",
            "/api/v1/memories",
            body(
                "namespace",
                "acme",
                "scope",
                channel,
                "actingFor",
                author,
                "source",
                "slack",
                "authority",
                "HUMAN",
                "memoryType",
                type,
                "text",
                text,
                "metadata",
                type.equals("decision") ? Map.of("rationale", "agreed by the team") : Map.of()),
            CONNECTOR.token());
    ok(response, 201);
    assertThat(data(response).path("metadata").path("author").asString()).isEqualTo(author);
  }

  private static HttpResponse<String> erase(ConfigurableApplicationContext app, boolean dryRun)
      throws Exception {
    return erase(app, erasureCommand(dryRun), SECRET);
  }

  private static Map<String, Object> erasureCommand(boolean dryRun) {
    return body(
        "tenantId", "acme",
        "subjectId", CHANNEL,
        "confirmSegment", "acme/" + CHANNEL,
        "requestId", "S9-author-records",
        "issuedBy", "untrusted-body-issuer",
        "author", "dana",
        "type", "semantic",
        "dryRun", dryRun);
  }

  private static HttpResponse<String> erase(
      ConfigurableApplicationContext app, Map<String, Object> command, String credential)
      throws Exception {
    return eraseJson(
        app, StructuredServerIntegrationTest.JSON.writeValueAsString(command), credential);
  }

  private static HttpResponse<String> eraseJson(
      ConfigurableApplicationContext app, String command, String credential) throws Exception {
    var port = StructuredServerIntegrationTest.port(app);
    var builder =
        HttpRequest.newBuilder(
                URI.create("http://127.0.0.1:" + port + "/api/v1/admin/erasure/records"))
            .timeout(Duration.ofSeconds(30))
            .header("Authorization", "Bearer " + CONNECTOR.token())
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(command));
    if (credential != null) {
      builder.header("X-Erasure-Credential", credential);
    }
    try (var client = HttpClient.newHttpClient()) {
      return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }
  }

  @Test
  void restoredOpaqueTaskStatusIsHiddenAndCannotBeCertifiedPurged() throws Exception {
    var credentials = directory.resolve("principals.json");
    write(credentials, fields(List.of(DANA, TOM, CONNECTOR)));
    var session =
        com.integrallis.memory.api.model.MemoryScope.of("acme", CHANNEL).withSession("old-task");
    var route = "/api/v1/tasks/old-task?userId=" + CHANNEL + "&namespace=acme";
    try (var app = boot(credentials)) {
      members(app, CHANNEL);
      remember(app, CHANNEL, "dana", "semantic", ERASED);
      remember(app, CHANNEL, "tom", "semantic", OTHER);
      var memory = app.getBean(Memory.class);
      memory
          .sessions()
          .serialized(
              session,
              () -> {
                memory
                    .sessions()
                    .recordSettled(
                        com.integrallis.memory.api.model.WorkingMemory.create(
                                session, java.time.Instant.now())
                            .withData("task", "settled")
                            .withData("task.outcome", "FAILED")
                            .withData("task.settlement", "DISCARDED")
                            .withData("task.reason", ERASED),
                        Duration.ofHours(24),
                        java.util.Map.of());
                return null;
              });
      var before = send(app, "GET", route, null, CONNECTOR.token());
      ok(before, 200);
      assertThat(before.body()).contains(ERASED);
    }
    var log = dataDirectory().resolve("sessions.log");
    var backup = Files.readAllBytes(log);
    try (var store = new com.integrallis.memory.store.embedded.FileDocumentStore(log)) {
      store.keysWithPrefix("wm-settled").forEach(store::delete);
      store.compact();
    }
    try (var app = boot(credentials)) {
      ok(erase(app, false), 200);
      app.getBean(Memory.class).purgePending();
      assertThat(
              app.getBean(Memory.class)
                  .erasureStatus("acme", "S9-author-records")
                  .orElseThrow()
                  .purgeStatus())
          .isEqualTo(com.integrallis.memory.api.erasure.PurgeStatus.PURGED);
    }
    for (int restore = 0; restore < 2; restore++) {
      Files.write(log, backup);
      try (var app = boot(credentials)) {
        var response = send(app, "GET", route, null, CONNECTOR.token());
        ok(response, 500);
        assertThat(response.body()).doesNotContain(ERASED);
        var memory = app.getBean(Memory.class);
        assertThat(memory.erasureStatus("acme", "S9-author-records").orElseThrow().purgeStatus())
            .isEqualTo(com.integrallis.memory.api.erasure.PurgeStatus.PENDING);
        org.assertj.core.api.Assertions.assertThatThrownBy(memory::purgePending)
            .isInstanceOf(RuntimeException.class);
        assertThat(memory.erasureStatus("acme", "S9-author-records").orElseThrow().purgeStatus())
            .isEqualTo(com.integrallis.memory.api.erasure.PurgeStatus.PENDING);
        var records =
            send(
                app,
                "GET",
                "/api/v1/records?namespace=acme&scope=" + CHANNEL,
                null,
                CONNECTOR.token());
        ok(records, 200);
        assertThat(records.body()).contains(OTHER).doesNotContain(ERASED);
      }
      assertThat(Files.readString(log)).contains("Willowglass731");
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void erasesASummaryCreatedThroughAuthenticatedSessionCompaction(boolean staging)
      throws Exception {
    var credentials = directory.resolve("principals.json");
    var dana =
        entry(
            "s9Dana000001",
            "dana",
            "user",
            Map.of(
                "tenants",
                List.of("acme"),
                "partitions",
                List.of(CHANNEL),
                "authorities",
                List.of("HUMAN")));
    var tom =
        entry(
            "s9Tom0000001",
            "tom",
            "user",
            Map.of(
                "tenants",
                List.of("acme"),
                "partitions",
                List.of(CHANNEL),
                "authorities",
                List.of("HUMAN")));
    write(credentials, fields(List.of(dana, tom, CONNECTOR)));
    try (var app = boot(credentials, false, true)) {
      members(app, CHANNEL);
      var texts = List.of(ERASED, OTHER, OUTSIDE);
      for (int i = 0; i < texts.size(); i++) {
        ok(
            send(
                app,
                "POST",
                "/api/v1/sessions/compacted/messages",
                body(
                    "userId",
                    CHANNEL,
                    "namespace",
                    "acme",
                    "role",
                    "user",
                    "content",
                    texts.get(i)),
                (i == 0 ? DANA : TOM).token()),
            201);
      }
      var query = "?userId=" + CHANNEL + "&namespace=acme";
      var promoted =
          send(app, "POST", "/api/v1/sessions/compacted/promote" + query, null, CONNECTOR.token());
      ok(promoted, 200);
      assertThat(data(promoted).path("promoted").asInt()).isEqualTo(3);
      var memory = app.getBean(Memory.class);
      var scope =
          com.integrallis.memory.api.model.MemoryScope.of("acme", CHANNEL).withSession("compacted");
      if (staging) {
        // Seed a second extraction awaiting promotion; erasure still runs through authenticated
        // HTTP.
        memory
            .sessions()
            .update(
                scope,
                java.time.Instant.now(),
                window ->
                    window.withMessages(
                        window.messages().stream()
                            .map(
                                turn ->
                                    new com.integrallis.memory.api.model.MemoryMessage(
                                        turn.role(),
                                        turn.content(),
                                        turn.createdAt(),
                                        java.util.Optional.empty(),
                                        turn.failed(),
                                        turn.id()))
                            .toList()));
        memory
            .sessions()
            .extractAndStage(
                scope,
                (messages, now) ->
                    messages.stream()
                        .limit(2)
                        .map(
                            turn ->
                                new com.integrallis.memory.api.extraction.ExtractedMemory(
                                    "episodic",
                                    "Pending " + turn.content(),
                                    List.of(),
                                    List.of(),
                                    java.util.Optional.empty(),
                                    List.of(turn.turnId())))
                        .toList(),
                java.time.Instant.now());
      }
      remember(app, CHANNEL, "dana", "decision", DECISION);
      var compacted =
          send(app, "POST", "/api/v1/sessions/compacted/compact" + query, null, CONNECTOR.token());
      ok(compacted, 200);
      assertThat(data(compacted).path("compacted").asInt()).isEqualTo(1);
      assertThat(data(compacted).path("summary").asString()).contains(ERASED);
      var command = new java.util.LinkedHashMap<>(erasureCommand(true));
      command.put("type", "episodic");
      var preview = erase(app, command, SECRET);
      ok(preview, 200);
      assertThat(data(preview).path("wouldEraseRecords").asInt()).isEqualTo(1);
      assertThat(data(preview).path("wouldEraseSourceTurns").asInt()).isEqualTo(1);
      command.put("dryRun", false);
      ok(erase(app, command, SECRET), 200);
      var session = send(app, "GET", "/api/v1/sessions/compacted" + query, null, CONNECTOR.token());
      ok(session, 200);
      assertThat(data(session).path("summary").isNull()).isTrue();
      assertThat(session.body()).doesNotContain(ERASED).contains(OTHER, OUTSIDE);
      if (staging)
        assertThat(memory.sessions().get(scope, java.time.Instant.now()).orElseThrow().staged())
            .extracting(com.integrallis.memory.api.model.MemoryRecord::content)
            .containsExactly("Pending " + OTHER);
      var records =
          send(
              app,
              "GET",
              "/api/v1/records?namespace=acme&scope=" + CHANNEL,
              null,
              CONNECTOR.token());
      ok(records, 200);
      assertThat(records.body()).doesNotContain(ERASED).contains(DECISION, OTHER, OUTSIDE);
      app.getBean(Memory.class).purgePending();
    }
    assertThat(Files.readString(dataDirectory().resolve("sessions.log")))
        .doesNotContain("Willowglass731");
  }

  @Test
  void authorErasureCoversLiveTierCopiesAndReportsTheirScope() throws Exception {
    var credentials = directory.resolve("principals.json");
    write(credentials, fields(List.of(DANA, TOM, CONNECTOR)));
    try (var app = boot(credentials, true)) {
      members(app, CHANNEL);
      remember(app, CHANNEL, "dana", "semantic", ERASED);
      remember(app, CHANNEL, "dana", "decision", DECISION);
      remember(app, CHANNEL, "tom", "semantic", OTHER);
      for (int i = 0; i < 3; i++)
        remember(app, CHANNEL, "tom", "semantic", "Public transport timetable note " + i);
      assertThat(records(app, CHANNEL)).contains("summary.global", ERASED, DECISION, OTHER);
      var preview = erase(app, true);
      ok(preview, 200);
      assertThat(data(preview).path("wouldEraseRecords").asInt()).isEqualTo(1);
      assertThat(data(preview).path("wouldEraseDerivedCopies").asInt()).isGreaterThan(0);
      assertThat(records(app, CHANNEL)).contains(ERASED);
      ok(erase(app, false), 200);
      assertThat(records(app, CHANNEL)).doesNotContain(ERASED).contains(DECISION, OTHER);
      app.getBean(Memory.class).purgePending();
      assertThat(DiskScan.find(dataDirectory(), ERASED)).isEmpty();
      remember(app, CHANNEL, "dana", "semantic", NEW);
      ok(erase(app, false), 200);
      assertThat(records(app, CHANNEL)).contains(NEW, DECISION, OTHER).doesNotContain(ERASED);
    }
    try (var app = boot(credentials, true)) {
      assertThat(records(app, CHANNEL)).contains(NEW, DECISION, OTHER).doesNotContain(ERASED);
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"duplicate-author", "duplicate-type", "trailing-object"})
  void ambiguousJsonCannotChangeTheErasureSelection(String malformed) throws Exception {
    var credentials = directory.resolve("principals.json");
    write(credentials, fields(List.of(DANA, TOM, CONNECTOR)));
    try (var app = boot(credentials)) {
      members(app, CHANNEL);
      remember(app, CHANNEL, "dana", "semantic", ERASED);
      remember(app, CHANNEL, "dana", "decision", DECISION);
      remember(app, CHANNEL, "tom", "semantic", OTHER);
      var json = StructuredServerIntegrationTest.JSON.writeValueAsString(erasureCommand(false));
      json =
          switch (malformed) {
            case "duplicate-author" ->
                json.substring(0, json.length() - 1) + ",\"author\":\"tom\"}";
            case "duplicate-type" ->
                json.substring(0, json.length() - 1) + ",\"type\":\"decision\"}";
            case "trailing-object" -> json + " {}";
            default -> throw new AssertionError(malformed);
          };
      var response = eraseJson(app, json, SECRET);
      assertThat(records(app, CHANNEL)).contains(ERASED, DECISION, OTHER);
      assertThat(app.getBean(Memory.class).erasurePurge().entries()).isEmpty();
      ok(response, 400);
    }
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "missing-credential",
        "wrong-credential",
        "outside-tenant",
        "wrong-confirmation",
        "missing-author",
        "blank-author",
        "unknown-type",
        "unknown-selector",
        "null-type",
        "blank-type",
        "string-dry-run",
        "numeric-author"
      })
  void refusedSelectionNeverBecomesWholeSegmentErasure(String refusal) throws Exception {
    var credentials = directory.resolve("principals.json");
    write(credentials, fields(List.of(DANA, TOM, CONNECTOR)));
    try (var app = boot(credentials)) {
      members(app, CHANNEL);
      remember(app, CHANNEL, "dana", "semantic", ERASED);
      remember(app, CHANNEL, "dana", "decision", DECISION);
      remember(app, CHANNEL, "tom", "semantic", OTHER);
      var command = erasureCommand(false);
      var credential = SECRET;
      int expected = 400;
      switch (refusal) {
        case "missing-credential" -> {
          credential = null;
          expected = 403;
        }
        case "wrong-credential" -> {
          credential = "not-the-erasure-credential";
          expected = 403;
        }
        case "outside-tenant" -> {
          command.put("tenantId", "outside");
          command.put("confirmSegment", "outside/" + CHANNEL);
          expected = 403;
        }
        case "wrong-confirmation" -> command.put("confirmSegment", "acme/ch-other");
        case "missing-author" -> command.remove("author");
        case "blank-author" -> command.put("author", " ");
        case "unknown-type" -> command.put("type", "not-a-registered-memory-type");
        case "unknown-selector" -> command.put("authors", List.of("dana"));
        case "null-type" -> command.put("type", null);
        case "blank-type" -> command.put("type", " ");
        case "string-dry-run" -> command.put("dryRun", "true");
        case "numeric-author" -> command.put("author", 42);
        default -> throw new AssertionError("unknown refusal fixture " + refusal);
      }
      var response = erase(app, command, credential);
      // Check non-mutation even when the response is wrong: a status alone is not an erasure gate.
      assertThat(records(app, CHANNEL)).contains(ERASED, DECISION, OTHER);
      assertThat(app.getBean(Memory.class).erasurePurge().entries()).isEmpty();
      for (var kept : List.of(ERASED, DECISION, OTHER)) {
        assertThat(DiskScan.find(dataDirectory(), kept))
            .as("untouched bytes: %s", kept)
            .isNotEmpty();
      }
      ok(response, expected);
    }
  }

  private static String records(ConfigurableApplicationContext app, String channel)
      throws Exception {
    var response =
        send(
            app, "GET", "/api/v1/records?namespace=acme&scope=" + channel, null, CONNECTOR.token());
    ok(response, 200);
    return response.body();
  }

  @Test
  void selectedAuthorsBytesLeaveDiskWhileDecisionsAndOtherAuthorsSurviveRestart() throws Exception {
    var credentials = directory.resolve("principals.json");
    write(credentials, fields(List.of(DANA, TOM, CONNECTOR)));
    try (var app = boot(credentials)) {
      members(app, CHANNEL);
      members(app, "ch-outside");
      remember(app, CHANNEL, "dana", "semantic", ERASED);
      remember(app, CHANNEL, "dana", "decision", DECISION);
      remember(app, CHANNEL, "tom", "semantic", OTHER);
      remember(app, "ch-outside", "dana", "semantic", OUTSIDE);
      assertThat(DiskScan.find(dataDirectory(), ERASED))
          .as("positive disk-scan control")
          .isNotEmpty();

      var preview = erase(app, true);
      ok(preview, 200);
      assertThat(data(preview).path("wouldEraseRecords").asLong()).isEqualTo(1);
      assertThat(records(app, CHANNEL)).contains(ERASED, DECISION, OTHER);

      var erased = erase(app, false);
      ok(erased, 200);
      assertThat(data(erased).path("recordsErased").asLong()).isEqualTo(1);
      assertThat(data(erased).path("issuedBy").asString()).isEqualTo("shared-secret-holder");
      assertThat(data(erased).path("purgeStatus").asString()).isEqualTo("PENDING");
      assertThat(records(app, CHANNEL)).contains(DECISION, OTHER).doesNotContain(ERASED);
      assertThat(records(app, "ch-outside")).contains(OUTSIDE);

      remember(app, CHANNEL, "dana", "semantic", NEW);
      var purged = app.getBean(Memory.class).erasurePurge().runNow();
      assertThat(purged).hasSize(1);
      assertThat(purged.getFirst().complete()).isTrue();
      assertThat(DiskScan.find(dataDirectory(), ERASED)).as("selected bytes after purge").isEmpty();
      for (var kept : List.of(DECISION, OTHER, OUTSIDE, NEW)) {
        assertThat(DiskScan.find(dataDirectory(), kept))
            .as("retained bytes: %s", kept)
            .isNotEmpty();
      }
    }
    try (var reopened = boot(credentials)) {
      assertThat(records(reopened, CHANNEL)).contains(DECISION, OTHER, NEW).doesNotContain(ERASED);
      assertThat(records(reopened, "ch-outside")).contains(OUTSIDE);
      assertThat(DiskScan.find(dataDirectory(), ERASED)).isEmpty();
      assertThat(reopened.getBean(Memory.class).erasurePurge().pending()).isEmpty();
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void preErasureBackupCannotRestoreSelectedRecordsOrEraseOtherAuthors(boolean afterLogicalDelete)
      throws Exception {
    var credentials = directory.resolve("principals.json");
    write(credentials, fields(List.of(DANA, TOM, CONNECTOR)));
    try (var app = boot(credentials)) {
      members(app, CHANNEL);
      remember(app, CHANNEL, "dana", "semantic", ERASED);
      remember(app, CHANNEL, "dana", "decision", DECISION);
      remember(app, CHANNEL, "tom", "semantic", OTHER);
      if (afterLogicalDelete) {
        ok(erase(app, false), 200);
      }
    }
    var backup = directory.resolve("pre-erasure-backup");
    copyTree(dataDirectory(), backup);
    try (var app = boot(credentials)) {
      ok(erase(app, false), 200);
      var purged = app.getBean(Memory.class).erasurePurge().runNow();
      assertThat(purged).hasSize(1);
      assertThat(purged.getFirst().complete()).isTrue();
      assertThat(DiskScan.find(dataDirectory(), ERASED)).isEmpty();
    }
    var afterErasure = directory.resolve("after-erasure-data");
    Files.move(dataDirectory(), afterErasure);
    copyTree(backup, dataDirectory());
    // As for whole-segment erasure, the ledger must survive independently of the restored data.
    assertThat(afterErasure.resolve("erasures.log")).isRegularFile();
    Files.copy(
        afterErasure.resolve("erasures.log"),
        dataDirectory().resolve("erasures.log"),
        StandardCopyOption.REPLACE_EXISTING);
    assertThat(DiskScan.find(dataDirectory(), ERASED))
        .as("backup restores selected bytes")
        .isNotEmpty();
    try (var restored = boot(credentials)) {
      assertThat(records(restored, CHANNEL)).contains(DECISION, OTHER).doesNotContain(ERASED);
      var purge = restored.getBean(Memory.class).erasurePurge();
      if (!afterLogicalDelete) {
        assertThat(purge.pending()).as("restored live records require a new purge").hasSize(1);
        assertThat(purge.runNow()).hasSize(1);
      }
      // A post-deletion backup has no live selected keys. A writer must still rewrite its old
      // log history and tombstoned vector payloads, before claiming it remains PURGED.

      assertThat(purge.pending()).isEmpty();
      assertThat(DiskScan.find(dataDirectory(), ERASED)).isEmpty();
      for (var kept : List.of(DECISION, OTHER)) {
        assertThat(DiskScan.find(dataDirectory(), kept))
            .as("retained after restore: %s", kept)
            .isNotEmpty();
      }
    }
  }

  @Test
  void restoringAnOlderSessionLogCannotResurrectAnErasedRecordThroughHttp() throws Exception {
    var credentials = directory.resolve("principals.json");
    write(credentials, fields(List.of(DANA, TOM, CONNECTOR)));
    var scope =
        com.integrallis.memory.api.model.MemoryScope.of("acme", CHANNEL)
            .withSession("restore-thread");
    try (var app = boot(credentials)) {
      members(app, CHANNEL);
      remember(app, CHANNEL, "dana", "semantic", ERASED);
      remember(app, CHANNEL, "dana", "decision", DECISION);
      remember(app, CHANNEL, "tom", "semantic", OTHER);
      var memory = app.getBean(Memory.class);
      var selected =
          memory.engine().records(scope.segment()).stream()
              .filter(record -> record.content().equals(ERASED))
              .findFirst()
              .orElseThrow();
      var now = java.time.Instant.now();
      // A historical working copy, before the session was cleared and erasure became possible.
      var copy =
          com.integrallis.memory.api.model.MemoryRecord.create(
              selected.id(), scope.segment(), "semantic", ERASED, Map.of(), now);
      var kept =
          com.integrallis.memory.api.model.MemoryRecord.create(
              "session-kept",
              scope.segment(),
              "semantic",
              "Surviving session candidate",
              Map.of(),
              now);
      memory
          .sessions()
          .save(
              com.integrallis.memory.api.model.WorkingMemory.create(scope, now)
                  .withMessages(
                      List.of(
                          com.integrallis.memory.api.model.MemoryMessage.user(
                              "Surviving conversation", now)))
                  .stage(copy)
                  .stage(kept));
    }
    var backup = Files.readAllBytes(dataDirectory().resolve("sessions.log"));
    try (var app = boot(credentials)) {
      var memory = app.getBean(Memory.class);
      memory.sessions().delete(scope, java.time.Instant.now());
      ok(erase(app, false), 200);
      memory.purgePending();
      assertThat(DiskScan.find(dataDirectory(), ERASED)).isEmpty();
    }
    Files.write(dataDirectory().resolve("sessions.log"), backup);
    assertThat(DiskScan.find(dataDirectory(), ERASED)).isNotEmpty();
    try (var app = boot(credentials)) {
      var response =
          send(
              app,
              "GET",
              "/api/v1/sessions/restore-thread?namespace=acme&userId=" + CHANNEL,
              null,
              CONNECTOR.token());
      ok(response, 200);
      assertThat(data(response).path("staged").asInt()).isEqualTo(1);
      assertThat(response.body()).contains("Surviving conversation");
      assertThat(records(app, CHANNEL)).contains(DECISION, OTHER).doesNotContain(ERASED);
      var memory = app.getBean(Memory.class);
      memory.purgePending();
      assertThat(memory.erasureStatus("acme", "S9-author-records").orElseThrow().purgeStatus())
          .isEqualTo(com.integrallis.memory.api.erasure.PurgeStatus.PURGED);
      assertThat(DiskScan.find(dataDirectory(), ERASED)).isEmpty();
      assertThat(DiskScan.find(dataDirectory(), "Surviving session candidate")).isNotEmpty();
    }
  }

  private static final String DANA_TURN = "Dana mentions her Quillmarsh562 medical leave dates";
  private static final String TOM_TURN = "Tom booked the Brackenford217 meeting room";

  /** A member who writes session turns with their own credential, so each turn is stamped. */
  private static Entry speaker(String id, String name) {
    return entry(
        id,
        name,
        "user",
        Map.of(
            "tenants",
            List.of("acme"),
            "partitions",
            List.of(CHANNEL),
            "authorities",
            List.of("HUMAN")));
  }

  private static void say(
      ConfigurableApplicationContext app, String session, Entry who, String text) throws Exception {
    ok(
        send(
            app,
            "POST",
            "/api/v1/sessions/" + session + "/messages",
            body("userId", CHANNEL, "namespace", "acme", "role", "user", "content", text),
            who.token()),
        201);
  }

  private static String session(ConfigurableApplicationContext app, String session)
      throws Exception {
    var response =
        send(
            app,
            "GET",
            "/api/v1/sessions/" + session + "?userId=" + CHANNEL + "&namespace=acme",
            null,
            CONNECTOR.token());
    ok(response, 200);
    return response.body();
  }

  private static String search(ConfigurableApplicationContext app, String mode, String query)
      throws Exception {
    var response =
        send(
            app,
            "POST",
            "/api/v1/memories/search",
            body("query", query, "userId", CHANNEL, "namespace", "acme", "mode", mode, "limit", 50),
            CONNECTOR.token());
    ok(response, 200);
    return response.body();
  }

  /** Every projection file the partition renders, concatenated. */
  private static String projection(ConfigurableApplicationContext app) throws Exception {
    var query = "?userId=" + CHANNEL + "&namespace=acme";
    var listed = send(app, "GET", "/api/v1/projection" + query, null, CONNECTOR.token());
    ok(listed, 200);
    var text = new StringBuilder();
    for (var file : data(listed)) {
      var read =
          send(
              app,
              "GET",
              "/api/v1/projection/" + file.path("path").asString() + query,
              null,
              CONNECTOR.token());
      ok(read, 200);
      text.append(read.body()).append('\n');
    }
    return text.toString();
  }

  private static Object engineField(Memory memory, String name) throws Exception {
    var field = com.integrallis.memory.core.MemoryStore.class.getDeclaredField(name);
    field.setAccessible(true);
    return field.get(memory.engine());
  }

  /** The lexical and vector index entries for {@code id}, read from the engine's own indexes. */
  private static List<String> indexEntries(Memory memory, String id, String text) throws Exception {
    var segment = com.integrallis.memory.api.model.MemoryScope.of("acme", CHANNEL);
    var lexical =
        ((java.util.Optional<?>) engineField(memory, "textIndex"))
            .map(com.integrallis.memory.api.store.TextIndex.class::cast)
            .orElseThrow();
    var vectors = (com.integrallis.memory.api.store.VectorIndex) engineField(memory, "index");
    var found = new java.util.ArrayList<String>();
    if (lexical.contains(segment, id)) found.add("lexical contains");
    if (vectors.contains(segment, id)) found.add("vector contains");
    for (var hit : lexical.search(text, 50)) if (hit.id().equals(id)) found.add("lexical search");
    var query = new ErasureLeavesNoBytesOnDiskTest.SpreadEmbedder().embedder().embed(text);
    for (var hit : vectors.search(query, 50)) if (hit.id().equals(id)) found.add("vector search");
    return found;
  }

  /**
   * An author's own session turns are the author's content even when no record was extracted from
   * them: author erasure removes them (with or without a type), leaves another speaker's turns, and
   * leaves no lexical or vector index entry, search hit or projection line behind.
   */
  @ParameterizedTest
  @ValueSource(strings = {"", "semantic"})
  void authorErasureRemovesTheAuthorsOwnSessionTurnsAndEveryIndexEntry(String type)
      throws Exception {
    var credentials = directory.resolve("principals.json");
    var dana = speaker("s9Dana000001", "dana");
    var tom = speaker("s9Tom0000001", "tom");
    write(credentials, fields(List.of(dana, tom, CONNECTOR)));
    String erasedId;
    try (var app = boot(credentials)) {
      members(app, CHANNEL);
      remember(app, CHANNEL, "dana", "semantic", ERASED);
      remember(app, CHANNEL, "dana", "decision", DECISION);
      remember(app, CHANNEL, "tom", "semantic", OTHER);
      say(app, "standup", dana, DANA_TURN);
      say(app, "standup", tom, TOM_TURN);
      var memory = app.getBean(Memory.class);
      var segment = com.integrallis.memory.api.model.MemoryScope.of("acme", CHANNEL);
      erasedId =
          memory.engine().records(segment).stream()
              .filter(record -> record.content().equals(ERASED))
              .findFirst()
              .orElseThrow()
              .id();
      // Positive controls: each probe sees the content before the erasure.
      assertThat(indexEntries(memory, erasedId, ERASED))
          .contains("lexical contains", "vector contains", "lexical search", "vector search");
      assertThat(search(app, "TEXT", "Willowglass731 Copperwing628")).contains(ERASED);
      assertThat(search(app, "VECTOR", ERASED)).contains(ERASED);
      assertThat(projection(app)).contains("Willowglass731");
      assertThat(session(app, "standup")).contains(DANA_TURN, TOM_TURN);

      var command = new java.util.LinkedHashMap<>(erasureCommand(true));
      if (type.isEmpty()) command.remove("type");
      else command.put("type", type);
      var preview = erase(app, command, SECRET);
      ok(preview, 200);
      assertThat(data(preview).path("wouldEraseRecords").asInt()).isEqualTo(type.isEmpty() ? 2 : 1);
      assertThat(data(preview).path("wouldEraseSourceTurns").asInt()).isEqualTo(1);
      assertThat(session(app, "standup")).contains(DANA_TURN);
      command.put("dryRun", false);
      ok(erase(app, command, SECRET), 200);

      assertThat(session(app, "standup")).doesNotContain(DANA_TURN).contains(TOM_TURN);
      var kept = records(app, CHANNEL);
      assertThat(kept).doesNotContain(ERASED).contains(OTHER);
      if (type.isEmpty()) assertThat(kept).doesNotContain(DECISION);
      else assertThat(kept).contains(DECISION);
      assertThat(indexEntries(memory, erasedId, ERASED)).isEmpty();
      assertThat(search(app, "TEXT", "Willowglass731 Copperwing628")).doesNotContain(ERASED);
      assertThat(search(app, "VECTOR", ERASED)).doesNotContain(ERASED);
      assertThat(search(app, "TEXT", "Quillmarsh562")).doesNotContain("Quillmarsh562");
      assertThat(projection(app)).doesNotContain("Willowglass731").doesNotContain("Quillmarsh562");

      memory.purgePending();
      assertThat(memory.erasureStatus("acme", "S9-author-records").orElseThrow().purgeStatus())
          .isEqualTo(com.integrallis.memory.api.erasure.PurgeStatus.PURGED);
      assertThat(DiskScan.find(dataDirectory(), "Willowglass731")).isEmpty();
      assertThat(DiskScan.find(dataDirectory(), "Quillmarsh562")).isEmpty();
      assertThat(DiskScan.find(dataDirectory(), "Brackenford217")).isNotEmpty();
      // The author writes again after offboarding review: the new turn is kept.
      say(app, "standup", dana, NEW);
      assertThat(session(app, "standup")).contains(NEW, TOM_TURN);
    }
    try (var app = boot(credentials)) {
      assertThat(session(app, "standup")).doesNotContain(DANA_TURN).contains(TOM_TURN, NEW);
      assertThat(indexEntries(app.getBean(Memory.class), erasedId, ERASED)).isEmpty();
      assertThat(DiskScan.find(dataDirectory(), "Quillmarsh562")).isEmpty();
    }
  }

  /**
   * A typed erasure whose record came from one of the author's turns used to remove that turn and
   * certify the erasure while the author's later, unextracted turn stayed in the transcript.
   */
  @Test
  void typedErasureAlsoTakesTheAuthorsUnextractedTurns() throws Exception {
    var credentials = directory.resolve("principals.json");
    var dana = speaker("s9Dana000001", "dana");
    var tom = speaker("s9Tom0000001", "tom");
    write(credentials, fields(List.of(dana, tom, CONNECTOR)));
    try (var app = boot(credentials)) {
      members(app, CHANNEL);
      say(app, "thread", dana, ERASED);
      say(app, "thread", tom, OTHER);
      var query = "?userId=" + CHANNEL + "&namespace=acme";
      ok(
          send(app, "POST", "/api/v1/sessions/thread/promote" + query, null, CONNECTOR.token()),
          200);
      say(app, "thread", dana, DANA_TURN);
      remember(app, CHANNEL, "dana", "decision", DECISION);
      var command = new java.util.LinkedHashMap<>(erasureCommand(true));
      command.put("type", "episodic");
      var preview = erase(app, command, SECRET);
      ok(preview, 200);
      assertThat(data(preview).path("wouldEraseRecords").asInt()).isEqualTo(1);
      assertThat(data(preview).path("wouldEraseSourceTurns").asInt()).isEqualTo(2);
      command.put("dryRun", false);
      ok(erase(app, command, SECRET), 200);
      assertThat(session(app, "thread"))
          .doesNotContain("Willowglass731")
          .doesNotContain("Quillmarsh562")
          .contains(OTHER);
      assertThat(records(app, CHANNEL)).doesNotContain(ERASED).contains(OTHER, DECISION);
      app.getBean(Memory.class).purgePending();
      assertThat(DiskScan.find(dataDirectory(), "Quillmarsh562")).isEmpty();
      assertThat(DiskScan.find(dataDirectory(), "Willowglass731")).isEmpty();
    }
  }

  private static final String SHARED_FACT = "The Rivermoss808 build server moves to rack Q";

  private static void sayAt(
      ConfigurableApplicationContext app, String session, Entry who, String text, String at)
      throws Exception {
    ok(sayAtResponse(app, session, who, text, at), 201);
  }

  private static HttpResponse<String> sayAtResponse(
      ConfigurableApplicationContext app, String session, Entry who, String text, String at)
      throws Exception {
    return send(
        app,
        "POST",
        "/api/v1/sessions/" + session + "/messages",
        body(
            "userId",
            CHANNEL,
            "namespace",
            "acme",
            "role",
            "user",
            "content",
            text,
            "occurredAt",
            at),
        who.token());
  }

  private static void promote(ConfigurableApplicationContext app, String session) throws Exception {
    var query = "?userId=" + CHANNEL + "&namespace=acme";
    ok(
        send(
            app,
            "POST",
            "/api/v1/sessions/" + session + "/promote" + query,
            null,
            CONNECTOR.token()),
        200);
  }

  /**
   * Tom states a claim, then Dana restates it: the restatement merge cites Dana's turn on Tom's
   * record. Erasing Dana can neither delete that turn (Tom's record would lose its evidence) nor
   * keep it and certify completion, so it refuses before mutation, in one session or across two.
   */
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void anAuthoredTurnCitedByAnotherAuthorsRecordRefusesBeforeMutation(boolean crossSession)
      throws Exception {
    var credentials = directory.resolve("principals.json");
    var dana = speaker("s9Dana000001", "dana");
    var tom = speaker("s9Tom0000001", "tom");
    write(credentials, fields(List.of(dana, tom, CONNECTOR)));
    try (var app = boot(credentials)) {
      members(app, CHANNEL);
      say(app, "echo", tom, SHARED_FACT);
      promote(app, "echo");
      var danaSession = crossSession ? "echo2" : "echo";
      say(app, danaSession, dana, SHARED_FACT);
      say(app, danaSession, dana, DANA_TURN);
      promote(app, danaSession);
      var memory = app.getBean(Memory.class);
      var segment = com.integrallis.memory.api.model.MemoryScope.of("acme", CHANNEL);
      var before = memory.engine().records(segment);
      assertThat(before)
          .as("the restatement merge cites Dana's turn on Tom's record")
          .anySatisfy(
              record -> {
                assertThat(record.metadata()).containsEntry("author", "tom");
                var local = record.metadata().getOrDefault("wm.sourceTurns", "");
                assertThat(
                        local.contains(",") || record.metadata().containsKey("wm.sourceTurnRefs"))
                    .as("cites a second turn: %s", record.metadata())
                    .isTrue();
              });
      var command = new java.util.LinkedHashMap<>(erasureCommand(true));
      command.remove("type");
      var preview = erase(app, command, SECRET);
      ok(preview, 409);
      assertThat(preview.body()).contains("another author's retained record");
      command.put("dryRun", false);
      var erased = erase(app, command, SECRET);
      ok(erased, 409);
      assertThat(memory.erasurePurge().entries()).isEmpty();
      assertThat(memory.engine().records(segment)).containsExactlyInAnyOrderElementsOf(before);
      assertThat(session(app, danaSession)).contains(DANA_TURN, SHARED_FACT);
    }
  }

  private static void answer(ConfigurableApplicationContext app, String session, String text)
      throws Exception {
    ok(
        send(
            app,
            "POST",
            "/api/v1/sessions/" + session + "/messages",
            body("userId", CHANNEL, "namespace", "acme", "role", "assistant", "content", text),
            CONNECTOR.token()),
        201);
  }

  /**
   * The assistant turn that directly answers an erased user turn goes with it, even when it quotes
   * the person; the reply to another speaker stays. Both are frozen in the certificate's source
   * turns and leave the disk on purge.
   */
  @Test
  void theReplyToAnErasedTurnIsErasedWithItAndOthersRepliesStay() throws Exception {
    var credentials = directory.resolve("principals.json");
    var dana = speaker("s9Dana000001", "dana");
    var tom = speaker("s9Tom0000001", "tom");
    write(credentials, fields(List.of(dana, tom, CONNECTOR)));
    try (var app = boot(credentials)) {
      members(app, CHANNEL);
      say(app, "bot", dana, DANA_TURN);
      answer(app, "bot", "Noted, Dana: your Quillmarsh562 leave is in the calendar");
      say(app, "bot", tom, TOM_TURN);
      answer(app, "bot", "Done: Pinecrest884 confirms the Brackenford217 room");
      var command = new java.util.LinkedHashMap<>(erasureCommand(true));
      command.remove("type");
      var preview = erase(app, command, SECRET);
      ok(preview, 200);
      assertThat(data(preview).path("wouldEraseSourceTurns").asInt()).isEqualTo(2);
      command.put("dryRun", false);
      var erased = erase(app, command, SECRET);
      ok(erased, 200);
      assertThat(data(erased).path("selection").path("sourceTurns").asInt()).isEqualTo(2);
      assertThat(session(app, "bot"))
          .doesNotContain("Quillmarsh562")
          .contains(TOM_TURN, "Pinecrest884");
      app.getBean(Memory.class).purgePending();
      assertThat(DiskScan.find(dataDirectory(), "Quillmarsh562")).isEmpty();
      assertThat(DiskScan.find(dataDirectory(), "Pinecrest884")).isNotEmpty();
    }
  }

  /** A person's unstamped user turn (a library or adapter write) refuses, naming the reason. */
  @Test
  void anUnstampedUserTurnRefusesErasureWithTheReason() throws Exception {
    var credentials = directory.resolve("principals.json");
    write(credentials, fields(List.of(DANA, TOM, CONNECTOR)));
    try (var app = boot(credentials)) {
      members(app, CHANNEL);
      remember(app, CHANNEL, "dana", "semantic", ERASED);
      var memory = app.getBean(Memory.class);
      var session =
          com.integrallis.memory.api.model.MemoryScope.of("acme", CHANNEL).withSession("library");
      var now = java.time.Instant.now();
      memory
          .sessions()
          .append(
              session,
              com.integrallis.memory.api.model.MemoryMessage.user(
                  "Unattributed Quillmarsh562", now),
              now,
              com.integrallis.memory.api.provenance.Trust.REPORTED);
      var command = new java.util.LinkedHashMap<>(erasureCommand(false));
      command.remove("type");
      var refused = erase(app, command, SECRET);
      ok(refused, 409);
      assertThat(refused.body()).contains("no author stamp");
      assertThat(memory.erasurePurge().entries()).isEmpty();
      assertThat(records(app, CHANNEL)).contains(ERASED);
    }
  }

  /** A new turn whose time-derived identity is an erased turn's is refused with 409, not a 500. */
  @Test
  void aTurnReusingAnErasedTurnsIdentityIsAConflict() throws Exception {
    var credentials = directory.resolve("principals.json");
    var dana = speaker("s9Dana000001", "dana");
    var tom = speaker("s9Tom0000001", "tom");
    write(credentials, fields(List.of(dana, tom, CONNECTOR)));
    var t0 = "2026-12-30T10:00:00Z";
    try (var app = boot(credentials)) {
      members(app, CHANNEL);
      sayAt(app, "slack", dana, DANA_TURN, t0);
      sayAt(app, "slack", tom, TOM_TURN, "2026-12-30T10:00:05Z");
      var command = new java.util.LinkedHashMap<>(erasureCommand(false));
      command.remove("type");
      ok(erase(app, command, SECRET), 200);
      var reused = sayAtResponse(app, "slack", tom, "Tom later Marigoldpass909", t0);
      ok(reused, 409);
      assertThat(reused.body()).contains("physically erased turn");
      sayAt(app, "slack", tom, "Tom later Marigoldpass909", "2026-12-30T10:00:06Z");
      assertThat(session(app, "slack"))
          .contains("Marigoldpass909", TOM_TURN)
          .doesNotContain("Quillmarsh562");
    }
  }

  /**
   * Interim behaviour for a rolling summary that folds several authors' turns (owner decision
   * pending: re-derive, retire or redact). The summary is retired whole: the other author's folded
   * text leaves the session with it, while their own records and later turns survive.
   */
  @Test
  void aSummaryMixingAuthorsIsRetiredWhole() throws Exception {
    var credentials = directory.resolve("principals.json");
    var dana = speaker("s9Dana000001", "dana");
    var tom = speaker("s9Tom0000001", "tom");
    write(credentials, fields(List.of(dana, tom, CONNECTOR)));
    try (var app = boot(credentials, false, true)) {
      members(app, CHANNEL);
      say(app, "mixed", dana, DANA_TURN);
      say(app, "mixed", tom, TOM_TURN);
      say(app, "mixed", tom, OTHER);
      say(app, "mixed", tom, OUTSIDE);
      var query = "?userId=" + CHANNEL + "&namespace=acme";
      ok(send(app, "POST", "/api/v1/sessions/mixed/promote" + query, null, CONNECTOR.token()), 200);
      var compacted =
          send(app, "POST", "/api/v1/sessions/mixed/compact" + query, null, CONNECTOR.token());
      ok(compacted, 200);
      assertThat(data(compacted).path("summary").asString()).contains(DANA_TURN, TOM_TURN);
      var command = new java.util.LinkedHashMap<>(erasureCommand(false));
      command.remove("type");
      ok(erase(app, command, SECRET), 200);
      var after = session(app, "mixed");
      assertThat(
              data(send(app, "GET", "/api/v1/sessions/mixed" + query, null, CONNECTOR.token()))
                  .path("summary")
                  .isNull())
          .isTrue();
      assertThat(after).doesNotContain(DANA_TURN).doesNotContain(TOM_TURN).contains(OTHER, OUTSIDE);
      assertThat(records(app, CHANNEL)).doesNotContain(DANA_TURN).contains(TOM_TURN, OTHER);
      app.getBean(Memory.class).purgePending();
      assertThat(DiskScan.find(dataDirectory(), "Quillmarsh562")).isEmpty();
    }
  }

  private static void copyTree(Path source, Path target) throws Exception {
    try (var paths = Files.walk(source)) {
      for (var path : paths.toList()) {
        var destination = target.resolve(source.relativize(path));
        if (Files.isDirectory(path)) {
          Files.createDirectories(destination);
        } else {
          Files.copy(path, destination);
        }
      }
    }
  }
}
