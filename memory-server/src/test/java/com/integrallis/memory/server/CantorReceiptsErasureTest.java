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

import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import tools.jackson.databind.JsonNode;

/**
 * #331: a segment erasure reaches the CANTOR model receipts ({@code
 * memory.server.cantor.receipts}).
 *
 * <p>A receipt keeps the exact request sent to the model and the model's reply. For an admission
 * the request carries the document verbatim (its text and {@code docId}); for an answer it carries
 * the question and the stored values offered as evidence. Both belong to the segment the call was
 * made for, and the receipts directory lives outside the data directory, so before #331 an erasure
 * left them on disk. Here two subjects of one tenant write and answer through the real recorded
 * model against a loopback endpoint; one is erased, and the receipts directory is scanned byte by
 * byte.
 */
class CantorReceiptsErasureTest {

  @TempDir Path directory;

  private static final String OWNER = StructuredServerIntegrationTest.OWNER;
  private static final tools.jackson.databind.ObjectMapper JSON =
      StructuredServerIntegrationTest.JSON;
  private static final String API_TOKEN = "api-token-0123456789012345678901234567890";

  private final AtomicInteger calls = new AtomicInteger();

  private Path guardedConfig() throws Exception {
    var path = directory.resolve("guarded.json");
    var account = new LinkedHashMap<>(StructuredServerIntegrationTest.account(OWNER, "owner"));
    account.put("subjects", List.of("subject", "other"));
    Files.writeString(
        path,
        JSON.writeValueAsString(
            Map.of(
                "dataDirectory",
                directory.resolve("data").toString(),
                "policies",
                Map.of(
                    "author",
                    Map.of(
                        "writers",
                        List.of("owner"),
                        "resolvers",
                        List.of("owner"),
                        "cardinality",
                        "one")),
                "contract",
                Map.of(
                    "version",
                    "cantor-guard-contract-v1",
                    "catalogVersion",
                    "receipts-catalog",
                    "epoch",
                    "2026-01-01",
                    "dateAttestors",
                    List.of("owner"),
                    "descriptors",
                    Map.of(
                        "author",
                        Map.of(
                            "entityId",
                            "Book",
                            "relationId",
                            "author",
                            "resourceId",
                            "facts",
                            "environment",
                            "test"))),
                "credentials",
                List.of(account))));
    return path;
  }

  /** A loopback stand-in for the model proxy, scripted per stage from the system instruction. */
  private HttpServer endpoint() throws Exception {
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/v1/chat/completions",
        exchange -> {
          calls.incrementAndGet();
          JsonNode body = JSON.readTree(exchange.getRequestBody().readAllBytes());
          String system = body.path("messages").get(0).path("content").asString();
          JsonNode user = JSON.readTree(body.path("messages").get(1).path("content").asString());
          Object content;
          if (system.startsWith("Extract only")) {
            String text = user.path("source").path("text").asString();
            String value = text.substring(text.lastIndexOf(' ') + 1, text.length() - 1);
            content =
                Map.of(
                    "claims",
                    List.of(
                        Map.of(
                            "subject",
                            "Book",
                            "relation",
                            "author",
                            "value",
                            value,
                            "operation",
                            "assert",
                            "start",
                            0,
                            "end",
                            text.codePointCount(0, text.length()))));
          } else if (system.startsWith("Decompose")) {
            content =
                Map.of(
                    "entity",
                    "Book",
                    "hops",
                    List.of(
                        Map.of("subquestion", "Who is the author of Book?", "property", "author")));
          } else if (system.startsWith("Choose the one declared relation")) {
            content = Map.of("relation", "author", "answers", true);
          } else if (system.startsWith("Match the exact")) {
            var support = user.path("packet").path("current_support");
            content =
                Map.of(
                    "status",
                    "answer",
                    "evidenceIds",
                    List.of(support.get(0).path("id").asString()));
          } else {
            content = Map.of();
          }
          byte[] reply =
              JSON.writeValueAsBytes(
                  Map.of(
                      "choices",
                      List.of(
                          Map.of(
                              "finish_reason",
                              "stop",
                              "message",
                              Map.of("content", JSON.writeValueAsString(content))))));
          exchange.sendResponseHeaders(200, reply.length);
          exchange.getResponseBody().write(reply);
          exchange.close();
        });
    server.start();
    return server;
  }

  private ConfigurableApplicationContext boot(Path config, int modelPort) {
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
            "--memory.server.structured.enabled=false",
            "--memory.server.guarded.enabled=true",
            "--memory.server.guarded.config=" + config,
            "--memory.server.cantor.enabled=true",
            "--memory.server.cantor.inference-enabled=true",
            "--memory.server.cantor.model-base-url=http://127.0.0.1:" + modelPort + "/v1",
            "--memory.server.cantor.model=receipts-fixture",
            "--memory.server.cantor.receipts=" + directory.resolve("receipts"));
  }

  private static HttpResponse<String> call(int port, String path, String token, Object body)
      throws Exception {
    var builder =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .timeout(Duration.ofSeconds(15));
    if (token != null) builder.header("Authorization", "Bearer " + token);
    if (path.endsWith("/erasure")) builder.header("X-Erasure-Credential", "correct-horse");
    builder
        .header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
    return HttpClient.newHttpClient().send(builder.build(), HttpResponse.BodyHandlers.ofString());
  }

  private static HttpResponse<String> erase(int port, String subject) throws Exception {
    return call(
        port,
        "/api/v1/admin/erasure",
        API_TOKEN,
        Map.of(
            "tenantId",
            "tenant",
            "subjectId",
            subject,
            "requestId",
            "DSAR-331",
            "issuedBy",
            "dpo@acme",
            "confirmSegment",
            "tenant/" + subject,
            "dryRun",
            false));
  }

  private static Map<String, Object> document(String docId, String author) {
    var doc = new LinkedHashMap<String, Object>();
    doc.put("docId", docId);
    doc.put("text", "1. The author of Book is " + author + ".");
    doc.put("recordedAt", 1);
    doc.put("validFrom", 1);
    doc.put("validTo", null);
    doc.put("resourceId", "facts");
    doc.put("environment", "test");
    return doc;
  }

  private static Map<String, Object> question() {
    var query = new LinkedHashMap<String, Object>();
    query.put("question", "Who is the author of Book?");
    query.put("validAt", 1);
    query.put("knownAt", 1);
    query.put("resourceId", "facts");
    query.put("environment", "test");
    query.put("k", 5);
    query.put("candidateLimit", 10);
    query.put("maxHops", 2);
    return query;
  }

  /** Every byte of every file under the receipts directory, names included. */
  private String receiptBytes() throws Exception {
    var all = new ByteArrayOutputStream();
    try (var paths = Files.walk(directory.resolve("receipts"))) {
      for (var path : paths.sorted().toList()) {
        all.write(path.toString().getBytes(StandardCharsets.UTF_8));
        all.write('\n');
        if (Files.isRegularFile(path)) all.write(Files.readAllBytes(path));
        all.write('\n');
      }
    }
    return all.toString(StandardCharsets.ISO_8859_1);
  }

  private static void assertAnswer(HttpResponse<String> response, String author) throws Exception {
    assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
    var data = JSON.readTree(response.body()).path("data");
    assertThat(data.path("status").asString()).as(response.body()).isEqualTo("answer");
    assertThat(data.path("answer").asString()).isEqualTo(author);
  }

  @Test
  void erasureRemovesTheSegmentsReceiptsAndKeepsAnotherSegmentsReceipts() throws Exception {
    var config = guardedConfig();
    var model = endpoint();
    try (var app = boot(config, model.getAddress().getPort())) {
      int port = StructuredServerIntegrationTest.port(app);
      var base = "/api/v1/cantor/tenant/";
      for (var pair : List.of(List.of("subject", "Oakhaven"), List.of("other", "Elmsworth"))) {
        var admission =
            call(
                port,
                base + pair.get(0) + "/documents",
                OWNER,
                document("doc-" + pair.get(0) + "-331", pair.get(1)));
        assertThat(admission.statusCode()).as(admission.body()).isEqualTo(200);
        assertThat(JSON.readTree(admission.body()).path("data").path("status").asString())
            .as(admission.body())
            .isEqualTo("accepted");
        assertAnswer(call(port, base + pair.get(0) + "/answer", OWNER, question()), pair.get(1));
      }
      // The receipts hold both segments' documents and the values offered as evidence.
      assertThat(receiptBytes())
          .contains("Oakhaven", "doc-subject-331", "Elmsworth", "doc-other-331");

      var erased = erase(port, "subject");
      assertThat(erased.statusCode()).as(erased.body()).isEqualTo(200);

      assertThat(receiptBytes())
          .doesNotContain("Oakhaven", "doc-subject-331")
          .contains("Elmsworth", "doc-other-331");
      assertThat(JSON.readTree(erased.body()).path("data").path("cantorReceiptsErased").asInt())
          .as(erased.body())
          .isEqualTo(4);

      // The other segment's receipts are intact: its answer replays from them with no delivery.
      int before = calls.get();
      assertAnswer(call(port, base + "other/answer", OWNER, question()), "Elmsworth");
      assertThat(calls.get()).isEqualTo(before);

      // The erased segment's admission is not served from a stale receipt: it is delivered again.
      var again =
          call(port, base + "subject/documents", OWNER, document("doc-subject-331", "Oakhaven"));
      assertThat(again.statusCode()).as(again.body()).isEqualTo(200);
      assertThat(calls.get()).isEqualTo(before + 1);
    } finally {
      model.stop(0);
    }
  }

  private ConfigurableApplicationContext bootPersistent(Path config, int modelPort) {
    return new SpringApplicationBuilder(
            MemoryServerApplication.class,
            StructuredServerIntegrationTest.DeterministicInference.class)
        .profiles("test")
        .run(
            "--server.port=0",
            "--server.address=127.0.0.1",
            "--memory.server.index=brute",
            "--memory.server.data-dir=" + directory.resolve("memory"),
            "--memory.server.audit.journal="
                + directory.resolve("memory").resolve("journal.ndjson"),
            // The ledger outside everything the restore below rolls back.
            "--memory.server.erasure.ledger=" + directory.resolve("ledger").resolve("erasures.log"),
            "--memory.server.erasure.enabled=true",
            "--memory.server.erasure.shared-secret=correct-horse",
            "--memory.server.token=" + API_TOKEN,
            "--memory.server.structured.enabled=false",
            "--memory.server.guarded.enabled=true",
            "--memory.server.guarded.config=" + config,
            "--memory.server.cantor.enabled=true",
            "--memory.server.cantor.inference-enabled=true",
            "--memory.server.cantor.model-base-url=http://127.0.0.1:" + modelPort + "/v1",
            "--memory.server.cantor.model=receipts-fixture",
            "--memory.server.cantor.receipts=" + directory.resolve("receipts"));
  }

  private static void copyTree(Path from, Path to) throws Exception {
    try (var paths = Files.walk(from)) {
      for (var path : paths.sorted().toList()) {
        var target = to.resolve(from.relativize(path).toString());
        if (Files.isDirectory(path)) {
          Files.createDirectories(target);
        } else {
          Files.copy(path, target);
        }
      }
    }
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) return;
    try (var paths = Files.walk(root)) {
      for (var path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
        Files.delete(path);
      }
    }
  }

  /** Every byte of every file under {@code root}. */
  private static String bytesUnder(Path root) throws Exception {
    var all = new ByteArrayOutputStream();
    try (var paths = Files.walk(root)) {
      for (var path : paths.sorted().toList()) {
        if (Files.isRegularFile(path)) all.write(Files.readAllBytes(path));
      }
    }
    return all.toString(StandardCharsets.ISO_8859_1);
  }

  /**
   * #317 restore guard: a backup of the guarded data directory ({@code structured.log}), the memory
   * data directory (journal included) and the receipts directory, taken before an erasure, is
   * restored after the erasure was purged. On start the guard erases the segment again in each of
   * them, the erasure is pending again rather than certified purged, and the next pass leaves none
   * of it on disk while the other subject is intact.
   */
  @Test
  void aFullRestoreFromBeforeAnErasureIsErasedAgainInTheStructuredLogAndTheReceipts()
      throws Exception {
    var config = guardedConfig();
    var model = endpoint();
    var restorable = List.of("data", "memory", "receipts");
    try {
      try (var app = bootPersistent(config, model.getAddress().getPort())) {
        int port = StructuredServerIntegrationTest.port(app);
        var base = "/api/v1/cantor/tenant/";
        for (var pair : List.of(List.of("subject", "Oakhaven"), List.of("other", "Elmsworth"))) {
          var admission =
              call(
                  port,
                  base + pair.get(0) + "/documents",
                  OWNER,
                  document("doc-" + pair.get(0) + "-317", pair.get(1)));
          assertThat(admission.statusCode()).as(admission.body()).isEqualTo(200);
        }
      }
      for (var name : restorable) {
        copyTree(directory.resolve(name), directory.resolve("backup").resolve(name));
      }
      try (var app = bootPersistent(config, model.getAddress().getPort())) {
        int port = StructuredServerIntegrationTest.port(app);
        var erased = erase(port, "subject");
        assertThat(erased.statusCode()).as(erased.body()).isEqualTo(200);
        app.getBean(com.integrallis.memory.facade.Memory.class).purgePending();
        for (var name : List.of("data", "receipts")) {
          assertThat(bytesUnder(directory.resolve(name))).doesNotContain("Oakhaven");
        }
      }
      // The restore: the three directories as the backup holds them; the ledger is not touched.
      for (var name : restorable) {
        deleteTree(directory.resolve(name));
        copyTree(directory.resolve("backup").resolve(name), directory.resolve(name));
      }
      assertThat(bytesUnder(directory.resolve("data"))).contains("Oakhaven");
      assertThat(bytesUnder(directory.resolve("receipts"))).contains("Oakhaven");
      try (var app = bootPersistent(config, model.getAddress().getPort())) {
        var memory = app.getBean(com.integrallis.memory.facade.Memory.class);
        assertThat(memory.erasureStatus("tenant", "DSAR-331").orElseThrow().purgeStatus().name())
            .isEqualTo("PENDING");

        memory.purgePending();

        for (var name : List.of("data", "memory", "receipts")) {
          assertThat(bytesUnder(directory.resolve(name))).as(name).doesNotContain("Oakhaven");
        }
        assertThat(bytesUnder(directory.resolve("data"))).contains("Elmsworth");
        assertThat(bytesUnder(directory.resolve("receipts"))).contains("Elmsworth");
        assertThat(memory.erasureStatus("tenant", "DSAR-331").orElseThrow().purgeStatus().name())
            .isEqualTo("PURGED");
      }
    } finally {
      model.stop(0);
    }
  }
}
