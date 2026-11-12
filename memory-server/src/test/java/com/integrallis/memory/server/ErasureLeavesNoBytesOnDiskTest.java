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
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * #317: a segment erased through {@code POST /api/v1/admin/erasure} on a server with a data
 * directory is hidden at once and answered {@code PENDING} with a {@code purgeDeadline}, while its
 * bytes are still on disk; the background purge pass, run by the server's own scheduler at the
 * deadline, then leaves none of its content in any file under that directory, and {@code GET
 * /api/v1/admin/erasure/{requestId}} answers {@code PURGED}. The files: the long-term log ({@code
 * memories.log}), the working-memory log ({@code sessions.log}), the attachments log, the
 * memory-mapped vector collection ({@code vectors/}), the structured journal ({@code
 * structured.log}), the audit journal (placed in the data directory here so it is scanned too), the
 * token, and any temporary or backup file an erasure leaves beside them. Every file is read as raw
 * bytes and searched in each encoding {@link DiskScan} knows, so a store that compressed or
 * re-encoded a value would still be caught.
 *
 * <p>Another subject's content is written beside it and must survive in the same files, and the
 * server must reopen over the rewritten files with it intact. Before the erasure the scan must find
 * the erased content too, so the test cannot pass because the scan is blind to some encoding.
 */
class ErasureLeavesNoBytesOnDiskTest {

  @TempDir Path directory;

  private static final String API_TOKEN = "api-token-0123456789012345678901234567890";
  private static final String OWNER = StructuredServerIntegrationTest.OWNER;
  private static final String REVIEWER = StructuredServerIntegrationTest.REVIEWER;
  private static final tools.jackson.databind.ObjectMapper JSON =
      StructuredServerIntegrationTest.JSON;

  /** Distinctive strings no other code path or fixture writes. */
  private static final String ERASED_MEMORY = "Quillfeather7Z9 keeps a zebra called Marmalade41";

  private static final String ERASED_TURN = "Zanzibarite88 said the vault code is 0451";
  private static final String ERASED_ADDRESS = "Wolframgate Lane 913";
  private static final String KEPT_MEMORY = "Brightwater22 keeps a heron called Juniper77";
  private static final String KEPT_TURN = "Copperfield55 said the gate code is 9081";
  private static final String KEPT_ADDRESS = "Saffronvale Road 274";

  private static final List<String> ERASED = List.of(ERASED_MEMORY, ERASED_TURN, ERASED_ADDRESS);
  private static final List<String> KEPT = List.of(KEPT_MEMORY, KEPT_TURN, KEPT_ADDRESS);

  /**
   * Near-orthogonal vectors per text, so no two memories are near-duplicates and each is admitted.
   */
  @Configuration
  static class SpreadEmbedder {
    @Bean
    Embedder embedder() {
      return new Embedder() {
        @Override
        public float[] embed(String text) {
          var random = new java.util.Random(text.hashCode());
          var vector = new float[64];
          for (var i = 0; i < vector.length; i++) {
            vector[i] = (float) random.nextGaussian();
          }
          return vector;
        }

        @Override
        public int dimension() {
          return 64;
        }
      };
    }
  }

  private Path data() {
    return directory.resolve("data");
  }

  private Path structuredConfig() throws Exception {
    var path = directory.resolve("structured.json");
    var policy =
        Map.of("writers", List.of("owner"), "resolvers", List.of("reviewer"), "cardinality", "one");
    var owner = new LinkedHashMap<>(StructuredServerIntegrationTest.account(OWNER, "owner"));
    owner.put("subjects", List.of("erased", "kept"));
    var reviewer =
        new LinkedHashMap<>(StructuredServerIntegrationTest.account(REVIEWER, "reviewer"));
    reviewer.put("subjects", List.of("erased", "kept"));
    Files.writeString(
        path,
        JSON.writeValueAsString(
            Map.of(
                "dataDirectory",
                data().toString(),
                "policies",
                Map.of("address", policy),
                "credentials",
                List.of(owner, reviewer))));
    return path;
  }

  private ConfigurableApplicationContext boot(Path config) {
    return new SpringApplicationBuilder(MemoryServerApplication.class, SpreadEmbedder.class)
        .profiles("test")
        .run(
            "--server.port=0",
            "--server.address=127.0.0.1",
            "--memory.server.index=vectors",
            "--memory.server.facts.enabled=false",
            "--memory.server.data-dir=" + data(),
            "--memory.server.audit.journal=" + data().resolve("journal.ndjson"),
            "--memory.server.erasure.enabled=true",
            "--memory.server.erasure.shared-secret=correct-horse",
            // A short window and no margin, so the scheduler's pass is due a few seconds after the
            // erasure and the test watches the real schedule run.
            "--memory.server.erasure.purge-window=PT6S",
            "--memory.server.erasure.purge-margin=PT0S",
            "--memory.server.token=" + API_TOKEN,
            "--memory.server.structured.enabled=true",
            "--memory.server.structured.config=" + config);
  }

  private static HttpResponse<String> call(int port, String path, String token, Object body)
      throws Exception {
    var builder =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .timeout(Duration.ofSeconds(30));
    if (token != null) builder.header("Authorization", "Bearer " + token);
    if (body == null) builder.GET();
    else
      builder
          .header("Content-Type", "application/json")
          .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
    return HttpClient.newHttpClient().send(builder.build(), HttpResponse.BodyHandlers.ofString());
  }

  private static void ok(HttpResponse<String> response, int status) {
    assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
  }

  private static void write(int port, String user, String memory, String turn, String address)
      throws Exception {
    ok(
        call(
            port,
            "/api/v1/memories",
            API_TOKEN,
            Map.of("memoryType", "semantic", "authority", "HUMAN", "userId", user, "text", memory)),
        201);
    ok(
        call(
            port,
            "/api/v1/sessions/chat-1/messages",
            API_TOKEN,
            Map.of("userId", user, "role", "user", "content", turn)),
        201);
    var event = StructuredServerIntegrationTest.event(user + "-home", address, 0, 0, List.of());
    assertThat(
            call(
                    port,
                    "/api/v1/structured/tenant/" + user + "/events",
                    OWNER,
                    Map.of("events", List.of(event)))
                .body())
        .contains("accepted");
  }

  private static tools.jackson.databind.JsonNode status(int port, String tenant, String requestId)
      throws Exception {
    var request =
        HttpRequest.newBuilder(
                URI.create(
                    "http://127.0.0.1:"
                        + port
                        + "/api/v1/admin/erasure/"
                        + requestId
                        + "?tenantId="
                        + tenant
                        + "&subjectId=erased"))
            .timeout(Duration.ofSeconds(30))
            .header("X-Erasure-Credential", "correct-horse")
            .header("Authorization", "Bearer " + API_TOKEN)
            .GET();
    var response =
        HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString());
    ok(response, 200);
    return JSON.readTree(response.body()).path("data");
  }

  private static tools.jackson.databind.JsonNode erase(int port, String tenant, String subject)
      throws Exception {
    var request =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/admin/erasure"))
            .timeout(Duration.ofSeconds(30))
            .header("Content-Type", "application/json")
            .header("X-Erasure-Credential", "correct-horse")
            .header("Authorization", "Bearer " + API_TOKEN)
            .POST(
                HttpRequest.BodyPublishers.ofString(
                    """
                    {"tenantId":"%s","subjectId":"%s","requestId":"DSAR-317-%s",\
                    "issuedBy":"dpo@acme","confirmSegment":"%s/%s","dryRun":false}"""
                        .formatted(tenant, subject, tenant, tenant, subject)));
    var response =
        HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString());
    ok(response, 200);
    return JSON.readTree(response.body()).path("data");
  }

  private static long memoryPasses(ConfigurableApplicationContext app) {
    return app.getBean(com.integrallis.memory.facade.Memory.class).erasurePurge().passes();
  }

  private final List<String> concurrentlyWritten = new java.util.ArrayList<>();

  @Test
  void anErasedSegmentLeavesNoBytesInAnyFileOfTheDataDirectoryAndTheOtherSurvivesARestart()
      throws Exception {
    var config = structuredConfig();
    try (var app = boot(config)) {
      int port = StructuredServerIntegrationTest.port(app);
      write(port, "erased", ERASED_MEMORY, ERASED_TURN, ERASED_ADDRESS);
      write(port, "kept", KEPT_MEMORY, KEPT_TURN, KEPT_ADDRESS);

      // The scan sees every string before the erasure, so it is not blind to how any store keeps
      // it; and it sees the memory in the vector collection, which keeps each record's text.
      for (var text : ERASED) {
        var hits = DiskScan.find(data(), text);
        System.out.println("[#317] before erasure: " + text + " -> " + hits);
        assertThat(hits).as("before erasure: %s", text).isNotEmpty();
      }
      assertThat(DiskScan.find(data().resolve("vectors"), ERASED_MEMORY))
          .as("the vector collection does not keep the memory's text (#330)")
          .isEmpty();

      // The long-term and working-memory segment is default/erased; the structured subject is
      // tenant/erased. Both are erased, the way an operator answers one request about one person.
      var first = erase(port, "default", "erased");
      var second = erase(port, "tenant", "erased");

      // Hidden at once, pending, and still on disk, as the answer says.
      for (var answer : List.of(first, second)) {
        assertThat(answer.path("purgeStatus").asString()).isEqualTo("PENDING");
        assertThat(java.time.Instant.parse(answer.path("purgeDeadline").asString()))
            .isEqualTo(java.time.Instant.parse(answer.path("erasedAt").asString()).plusSeconds(6));
        assertThat(answer.path("purgedAt").isNull()).isTrue();
      }
      assertThat(call(port, "/api/v1/records?userId=erased", API_TOKEN, null).body())
          .doesNotContain(ERASED_MEMORY);
      assertThat(call(port, "/api/v1/structured/tenant/erased/snapshot", OWNER, null).body())
          .doesNotContain(ERASED_ADDRESS);
      var pendingOnDisk = new LinkedHashMap<String, List<String>>();
      for (var text : ERASED) {
        pendingOnDisk.put(text, DiskScan.find(data(), text));
      }
      System.out.println("[#317] after erasure, before the purge: " + pendingOnDisk);
      assertThat(pendingOnDisk.get(ERASED_MEMORY)).as("still on disk while pending").isNotEmpty();
      assertThat(status(port, "default", "DSAR-317-default").path("purgeStatus").asString())
          .isEqualTo("PENDING");

      // Writers keep writing to the vectors-backed store while the scheduler's pass runs at the
      // first deadline and purges both erasures in one pass; every write must survive.
      var written = new java.util.concurrent.CopyOnWriteArrayList<String>();
      var stop = new java.util.concurrent.atomic.AtomicBoolean();
      var writers = java.util.concurrent.Executors.newFixedThreadPool(2);
      var writing = new java.util.ArrayList<java.util.concurrent.Future<?>>();
      for (var w = 0; w < 2; w++) {
        var worker = w;
        writing.add(
            writers.submit(
                () -> {
                  for (var n = 0; !stop.get(); n++) {
                    var text = "Concurrent note " + worker + "-" + n + " from Larkspur19";
                    var response =
                        call(
                            port,
                            "/api/v1/memories",
                            API_TOKEN,
                            Map.of(
                                "memoryType",
                                "semantic",
                                "authority",
                                "HUMAN",
                                "userId",
                                "kept",
                                "text",
                                text));
                    assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
                    written.add(text);
                  }
                  return null;
                }));
      }
      try {
        var deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
        while (!(status(port, "default", "DSAR-317-default")
                .path("purgeStatus")
                .asString()
                .equals("PURGED")
            && status(port, "tenant", "DSAR-317-tenant")
                .path("purgeStatus")
                .asString()
                .equals("PURGED"))) {
          assertThat(System.nanoTime()).as("the purge pass ran within 60 s").isLessThan(deadline);
          Thread.sleep(250);
        }
        Thread.sleep(250);
      } finally {
        stop.set(true);
        for (var future : writing) {
          future.get(30, java.util.concurrent.TimeUnit.SECONDS);
        }
        writers.shutdownNow();
      }
      System.out.println("[#317] concurrent writes during the purge: " + written.size());
      assertThat(written).isNotEmpty();
      var purged = status(port, "default", "DSAR-317-default");
      assertThat(purged.path("purgedAt").isNull()).isFalse();
      assertThat(memoryPasses(app)).isEqualTo(1);
      concurrentlyWritten.addAll(written);

      // Every erased string at once, so a failure names every file still holding any of them.
      var left = new LinkedHashMap<String, List<String>>();
      for (var text : ERASED) {
        left.put(text, DiskScan.find(data(), text));
      }
      System.out.println("[#317] after the purge: " + left);
      System.out.println("[#317] files scanned: " + DiskScan.files(data()));
      assertThat(left).as("after the purge").allSatisfy((text, hits) -> assertThat(hits).isEmpty());
      for (var text : KEPT) {
        assertThat(DiskScan.find(data(), text)).as("kept: %s", text).isNotEmpty();
      }
    }
    try (var app = boot(config)) {
      int port = StructuredServerIntegrationTest.port(app);
      var keptRecords = call(port, "/api/v1/records?userId=kept", API_TOKEN, null).body();
      assertThat(keptRecords).contains(KEPT_MEMORY);
      for (var text : concurrentlyWritten) {
        assertThat(keptRecords).as("written during the purge").contains(text);
      }
      assertThat(call(port, "/api/v1/records?userId=erased", API_TOKEN, null).body())
          .doesNotContain(ERASED_MEMORY);
      assertThat(call(port, "/api/v1/sessions/chat-1?userId=kept", API_TOKEN, null).body())
          .contains(KEPT_TURN);
      assertThat(call(port, "/api/v1/structured/tenant/kept/snapshot", OWNER, null).body())
          .contains(KEPT_ADDRESS);
      for (var text : ERASED) {
        assertThat(DiskScan.find(data(), text)).as("after reopening: %s", text).isEmpty();
      }
    }
  }
}
