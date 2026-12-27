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

import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.store.vectors.ObjectStoreFloor;
import com.integrallis.vectors.storage.backend.S3StorageBackend;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.ConfigurableApplicationContext;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;

/** The same complete floor conformance scenario on the CI service and an opt-in live provider. */
class S3FloorQualificationTest {
  private static final String ERASED = "Copperwing61 keeps an alpaca called Saffron82";
  private static final String KEPT = "Silverfin61 keeps a tortoise called Marigold93";
  private static final Map<String, String> APPROVAL =
      Map.of("X-Erasure-Credential", "floor-qualification-approval");
  private static final List<String> LOGS =
      List.of("memories.log", "sessions.log", "attachments.log", "erasures.log");

  @TempDir Path directory;

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  @Timeout(value = 10, unit = TimeUnit.MINUTES)
  void qualifiesSeaweedFloor(boolean incremental) throws Exception {
    try (var service = SeaweedS3Fixture.container()) {
      service.start();
      try (var client = SeaweedS3Fixture.client(service)) {
        client.createBucket(request -> request.bucket("memory-floor-qualification"));
        String previousKey = System.getProperty("aws.accessKeyId");
        String previousSecret = System.getProperty("aws.secretAccessKey");
        System.setProperty("aws.accessKeyId", SeaweedS3Fixture.ACCESS_KEY);
        System.setProperty("aws.secretAccessKey", SeaweedS3Fixture.SECRET_KEY);
        try {
          qualify(
              client,
              "memory-floor-qualification",
              "us-east-1",
              SeaweedS3Fixture.endpoint(service).toString(),
              "seaweedfs",
              UUID.randomUUID(),
              incremental);
        } finally {
          restoreProperty("aws.accessKeyId", previousKey);
          restoreProperty("aws.secretAccessKey", previousSecret);
        }
      }
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  @Tag("live-object-store")
  @Timeout(value = 10, unit = TimeUnit.MINUTES)
  void qualifiesLiveFloor(boolean incremental) throws Exception {
    String bucket = System.getenv("MEMORY_LIVE_S3_BUCKET");
    String region = System.getenv("MEMORY_LIVE_S3_REGION");
    Assumptions.assumeTrue(
        bucket != null && !bucket.isBlank() && region != null && !region.isBlank(),
        "opt-in: set MEMORY_LIVE_S3_BUCKET and MEMORY_LIVE_S3_REGION");
    String endpoint = System.getenv().getOrDefault("MEMORY_LIVE_S3_ENDPOINT", "");
    String run = System.getenv("MEMORY_LIVE_S3_RUN_ID");
    UUID runId = run == null ? UUID.randomUUID() : UUID.fromString(run);
    var builder = S3Client.builder().region(Region.of(region)).forcePathStyle(true);
    if (!endpoint.isBlank()) builder.endpointOverride(URI.create(endpoint));
    try (var client = builder.build()) {
      qualify(client, bucket, region, endpoint, "live", runId, incremental);
    }
  }

  private void qualify(
      S3Client client,
      String bucket,
      String region,
      String endpoint,
      String service,
      UUID run,
      boolean incremental)
      throws Exception {
    String mode = incremental ? "incremental" : "full";
    String prefix = "memory-floor-it/" + run + "/" + mode + "/";
    var backend = new S3StorageBackend(client, bucket);
    var receipt = new LinkedHashMap<String, Object>();
    receipt.put("service", service);
    receipt.put("mode", mode);
    receipt.put("prefix", prefix);
    receipt.put("status", "failed");
    // Never adopt or delete an existing namespace, even on a failed preflight.
    assertThat(backend.list(prefix)).as("fresh run prefix").isEmpty();
    String[] settings = {
      "--memory.server.storage.backend=s3",
      "--memory.server.storage.bucket=" + bucket,
      "--memory.server.storage.region=" + region,
      "--memory.server.storage.endpoint=" + endpoint,
      "--memory.server.storage.prefix=" + prefix,
      "--memory.server.storage.incremental-vectors=" + incremental,
      "--memory.server.storage.retain-generations=16",
      "--memory.server.storage.commit-interval=PT1H",
      "--memory.server.erasure.enabled=true",
      "--memory.server.erasure.shared-secret=floor-qualification-approval",
      "--memory.server.erasure.purge-window=PT1H",
      "--memory.server.erasure.purge-margin=PT0S"
    };
    try {
      receipt.put("stage", "initial-write");
      Path first = directory.resolve("first");
      try (var app = ObjectStorageRestoreHttpTest.boot(first, settings)) {
        remember(app, "erased", ERASED);
        assertThat(ObjectStorageRestoreHttpTest.config(app))
            .containsEntry("storage.vectorShipping", mode);
      }
      long historical = ObjectStoreFloor.retainedGenerations(backend, prefix).getLast();
      receipt.put("historicalGeneration", historical);
      var original = ObjectStorageRestoreHttpTest.hashes(first);
      assertThat(original).containsKeys(LOGS.toArray(String[]::new));

      receipt.put("stage", "cold-restore");
      Path second = directory.resolve("second");
      try (var app = ObjectStorageRestoreHttpTest.boot(second, settings)) {
        var config = ObjectStorageRestoreHttpTest.config(app);
        assertThat(config).containsEntry("storage.restoredFromBucket", "true");
        receipt.put("restoreMillis", Long.parseLong(config.get("storage.restoreMillis")));
        receipt.put("restoredGeneration", Long.parseLong(config.get("storage.restoredGeneration")));
        var restored = ObjectStorageRestoreHttpTest.hashes(second);
        var compared = new java.util.TreeMap<String, String>();
        for (String log : LOGS) {
          assertThat(restored.get(log)).as(log).isEqualTo(original.get(log));
          compared.put(log, restored.get(log));
        }
        String generation =
            restored.keySet().stream()
                .filter(name -> name.startsWith("vectors/gen-"))
                .map(name -> name.substring(0, name.indexOf('/', "vectors/".length())))
                .max(String::compareTo)
                .orElseThrow();
        var originalGeneration =
            original.entrySet().stream()
                .filter(entry -> entry.getKey().startsWith(generation + "/"))
                .collect(java.util.stream.Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
        var restoredGeneration =
            restored.entrySet().stream()
                .filter(entry -> entry.getKey().startsWith(generation + "/"))
                .collect(java.util.stream.Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
        assertThat(restoredGeneration).isNotEmpty().isEqualTo(originalGeneration);
        compared.putAll(restoredGeneration);
        receipt.put("matchedFileHashes", compared);
        assertThat(ObjectStorageRestoreHttpTest.search(app, "erased", "alpaca")).contains(ERASED);
        remember(app, "kept", KEPT);
      }

      Path vectorRoot = second.resolve("vectors");
      long segmentedGeneration =
          com.integrallis.vectors.db.storage.GenerationDirectory.readCurrent(vectorRoot);
      var segmentedManifest =
          com.integrallis.vectors.db.storage.Manifest.readFrom(
              vectorRoot
                  .resolve(
                      com.integrallis.vectors.db.storage.FileFormat.generationDirName(
                          segmentedGeneration))
                  .resolve(com.integrallis.vectors.db.storage.FileFormat.MANIFEST_FILE));
      assertThat(segmentedManifest.segmentedPayloads())
          .as("the subsequent cold restore and erasure must exercise immutable payload parts")
          .isTrue();
      receipt.put("segmentedGeneration", segmentedGeneration);

      receipt.put("stage", "historical-query");
      Path older = directory.resolve("older");
      ObjectStoreFloor.restoreAt(backend, prefix, historical, older);
      try (var app =
          ObjectStorageRestoreHttpTest.boot(older, "--memory.server.storage.backend=none")) {
        assertThat(ObjectStorageRestoreHttpTest.search(app, "erased", "alpaca")).contains(ERASED);
        assertThat(ObjectStorageRestoreHttpTest.search(app, "kept", "tortoise"))
            .doesNotContain(KEPT);
      }
      receipt.put("historicalQueryPassed", true);

      receipt.put("stage", "erasure");
      Path third = directory.resolve("third");
      try (var app = ObjectStorageRestoreHttpTest.boot(third, settings)) {
        var positive = scan(backend, prefix);
        assertThat(positive.erased()).isTrue();
        assertThat(positive.kept()).isTrue();
        receipt.put("beforeErasure", positive);
        var response =
            ObjectStorageRestoreHttpTest.send(
                app,
                "POST",
                "/api/v1/admin/erasure",
                Map.of(
                    "tenantId", "default",
                    "subjectId", "erased",
                    "requestId", "LIVE-FLOOR-61",
                    "issuedBy", "untrusted-caller-claim",
                    "confirmSegment", "default/erased",
                    "dryRun", false),
                APPROVAL);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(response.body()).contains("\"purgeStatus\":\"PENDING\"");
        assertThat(response.body()).doesNotContain("untrusted-caller-claim");
        assertThat(scan(backend, prefix).erased()).as("retained history before purge").isTrue();
        assertThat(app.getBean(Memory.class).erasurePurge().runNow()).hasSize(1);
        var status =
            ObjectStorageRestoreHttpTest.send(
                app,
                "GET",
                "/api/v1/admin/erasure/LIVE-FLOOR-61?tenantId=default&subjectId=erased",
                null,
                APPROVAL);
        assertThat(status.statusCode()).as(status.body()).isEqualTo(200);
        assertThat(status.body()).contains("\"purgeStatus\":\"PURGED\"");
        var purged = scan(backend, prefix);
        assertThat(purged.erased()).isFalse();
        assertThat(purged.kept()).isTrue();
        receipt.put("afterPurge", purged);
        assertThat(DiskScan.find(third, ERASED)).isEmpty();
      }

      receipt.put("stage", "restore-after-purge");
      try (var app =
          ObjectStorageRestoreHttpTest.boot(directory.resolve("after-purge"), settings)) {
        assertThat(ObjectStorageRestoreHttpTest.config(app))
            .containsEntry("storage.restoredFromBucket", "true");
        assertThat(ObjectStorageRestoreHttpTest.search(app, "erased", "alpaca"))
            .doesNotContain(ERASED);
        assertThat(ObjectStorageRestoreHttpTest.search(app, "kept", "tortoise")).contains(KEPT);
        assertThat(app.getBean(Memory.class).erasurePurge().pending()).isEmpty();
      }
      receipt.put("stage", "complete");
    } catch (Exception | AssertionError failure) {
      receipt.put("failureClass", failure.getClass().getName());
      throw failure;
    } finally {
      try {
        var keys = backend.list(prefix);
        for (String key : keys) {
          if (!key.startsWith(prefix)) throw new IllegalStateException("unscoped cleanup key");
          backend.delete(key);
        }
        var remaining = backend.list(prefix);
        receipt.put("cleanupDeletedObjects", keys.size());
        receipt.put("cleanupRemainingObjects", remaining.size());
        assertThat(remaining).as("run prefix after cleanup").isEmpty();
        if ("complete".equals(receipt.get("stage"))) receipt.put("status", "passed");
      } catch (Exception | AssertionError cleanupFailure) {
        receipt.put("cleanupFailureClass", cleanupFailure.getClass().getName());
        throw cleanupFailure;
      } finally {
        Path output = Path.of("build", "s3-floor-qualification", service + "-" + mode + ".json");
        Files.createDirectories(output.getParent());
        Files.writeString(output, ObjectStorageRestoreHttpTest.JSON.writeValueAsString(receipt));
      }
    }
  }

  private static void remember(ConfigurableApplicationContext app, String user, String text)
      throws Exception {
    var response =
        ObjectStorageRestoreHttpTest.send(
            app,
            "POST",
            "/api/v1/memories",
            Map.of("userId", user, "memoryType", "semantic", "authority", "HUMAN", "text", text));
    assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
  }

  private static Scan scan(S3StorageBackend backend, String prefix) throws Exception {
    var keys = backend.list(prefix);
    assertThat(keys.size()).as("run object bound").isLessThanOrEqualTo(1000);
    long bytes = 0;
    boolean erased = false;
    boolean kept = false;
    for (String key : keys) {
      assertThat(key).startsWith(prefix);
      byte[] value = backend.get(key);
      assertThat(value).as("listed object remains readable").isNotNull();
      bytes += value.length;
      assertThat(bytes).as("run payload bound").isLessThanOrEqualTo(100L * 1024 * 1024);
      String text = new String(value, StandardCharsets.UTF_8);
      erased |= text.contains(ERASED);
      kept |= text.contains(KEPT);
    }
    return new Scan(keys.size(), bytes, erased, kept);
  }

  private record Scan(int objects, long bytes, boolean erased, boolean kept) {}

  private static void restoreProperty(String key, String value) {
    if (value == null) System.clearProperty(key);
    else System.setProperty(key, value);
  }
}
