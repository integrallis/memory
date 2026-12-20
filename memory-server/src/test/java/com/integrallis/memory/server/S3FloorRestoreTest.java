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
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;

/**
 * #61 against real S3: {@code memory.server.storage.backend=s3}, a server writes a scope, a second
 * server on an empty data directory restores it from the bucket alone, byte for byte.
 *
 * <p>Two arms. <b>MinIO</b> in a container runs wherever Docker does, and must run in CI: without
 * Docker it is skipped locally and fails when {@code CI} is set. The official {@code minio/minio}
 * image is no longer pullable anonymously from Docker Hub or quay.io (both answer 401 as of
 * 2026-12-02), so the container is Pigsty's build of the same server ({@code pgsty/minio}), pinned
 * by release; it is an external test service only, nothing of it is packaged. <b>Live</b> runs
 * against a real bucket only when {@code MEMORY_LIVE_S3_BUCKET} and {@code MEMORY_LIVE_S3_REGION}
 * are set (optionally {@code MEMORY_LIVE_S3_ENDPOINT} for R2 and other S3-compatible stores), with
 * credentials from the environment's default AWS chain; it writes under a fresh prefix and leaves
 * it for the bucket's own lifecycle.
 *
 * <p>Credentials reach the server the one way the server accepts them, the SDK's default provider
 * chain: here the {@code aws.accessKeyId} / {@code aws.secretAccessKey} system properties, set for
 * the MinIO arm and cleared after it. No {@code memory.server.storage.*} property carries one.
 */
class S3FloorRestoreTest {

  static final String MINIO_IMAGE = "pgsty/minio:RELEASE.2026-08-04T00-00-00Z";
  private static final String USER = "memory-floor-test";
  private static final String PASSWORD = "memory-floor-test-password";

  @TempDir Path temp;

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void restoresFromMinioByteForByte(boolean incremental) throws Exception {
    var docker = DockerClientFactory.instance().isDockerAvailable();
    if (!docker && System.getenv("CI") != null) {
      throw new IllegalStateException("CI must run the MinIO restore test, and Docker is missing");
    }
    Assumptions.assumeTrue(docker, "Docker is not available; the MinIO arm runs in CI");
    try (var minio =
        new GenericContainer<>(MINIO_IMAGE)
            .withEnv("MINIO_ROOT_USER", USER)
            .withEnv("MINIO_ROOT_PASSWORD", PASSWORD)
            .withCommand("server", "/data")
            .withExposedPorts(9000)
            .waitingFor(Wait.forHttp("/minio/health/live").forPort(9000))) {
      minio.start();
      var endpoint = "http://" + minio.getHost() + ":" + minio.getMappedPort(9000);
      try (var admin =
          S3Client.builder()
              .endpointOverride(URI.create(endpoint))
              .region(Region.US_EAST_1)
              .credentialsProvider(
                  StaticCredentialsProvider.create(AwsBasicCredentials.create(USER, PASSWORD)))
              .forcePathStyle(true)
              .build()) {
        admin.createBucket(CreateBucketRequest.builder().bucket("memory-floor").build());
      }
      System.setProperty("aws.accessKeyId", USER);
      System.setProperty("aws.secretAccessKey", PASSWORD);
      try {
        restoreRoundTrip(
            "memory-floor", "us-east-1", endpoint, "minio/" + UUID.randomUUID() + "/", incremental);
      } finally {
        System.clearProperty("aws.accessKeyId");
        System.clearProperty("aws.secretAccessKey");
      }
    }
  }

  @Test
  @Tag("live-object-store")
  void restoresFromALiveBucketByteForByte() throws Exception {
    var bucket = System.getenv("MEMORY_LIVE_S3_BUCKET");
    var region = System.getenv("MEMORY_LIVE_S3_REGION");
    Assumptions.assumeTrue(
        bucket != null && !bucket.isBlank() && region != null && !region.isBlank(),
        "opt-in: set MEMORY_LIVE_S3_BUCKET and MEMORY_LIVE_S3_REGION");
    var endpoint = System.getenv("MEMORY_LIVE_S3_ENDPOINT");
    restoreRoundTrip(
        bucket,
        region,
        endpoint == null ? "" : endpoint,
        "memory-floor-it/" + UUID.randomUUID() + "/",
        false);
  }

  private void restoreRoundTrip(
      String bucket, String region, String endpoint, String prefix, boolean incremental)
      throws Exception {
    var storage =
        new String[] {
          "--memory.server.storage.backend=s3",
          "--memory.server.storage.bucket=" + bucket,
          "--memory.server.storage.region=" + region,
          "--memory.server.storage.endpoint=" + endpoint,
          "--memory.server.storage.prefix=" + prefix,
          "--memory.server.storage.incremental-vectors=" + incremental,
          "--memory.server.storage.commit-interval=PT0.2S"
        };
    var first = temp.resolve("first");
    try (var app = ObjectStorageRestoreHttpTest.boot(first, storage)) {
      var stored =
          ObjectStorageRestoreHttpTest.send(
              app,
              "POST",
              "/api/v1/memories",
              Map.of(
                  "userId",
                  "floor-user",
                  "memoryType",
                  "semantic",
                  "text",
                  "Jordan keeps bees on the roof in Lisbon.",
                  "authority",
                  "AGENT"));
      assertThat(stored.statusCode()).isEqualTo(201);
      assertThat(ObjectStorageRestoreHttpTest.config(app))
          .containsEntry("storage.backend", "s3")
          .containsEntry("storage.vectorShipping", incremental ? "incremental" : "full")
          .containsEntry("storage.bucket", bucket)
          .containsEntry("storage.endpoint", endpoint);
    }
    var written = ObjectStorageRestoreHttpTest.hashes(first);
    var second = temp.resolve("second");
    try (var app = ObjectStorageRestoreHttpTest.boot(second, storage)) {
      var config = ObjectStorageRestoreHttpTest.config(app);
      assertThat(config)
          .containsEntry("storage.restoredFromBucket", "true")
          .containsEntry("storage.vectorShipping", incremental ? "incremental" : "full");
      System.out.println(
          "[S3FloorRestoreTest] restore from "
              + (endpoint.isBlank() ? "s3" : endpoint)
              + " took "
              + config.get("storage.restoreMillis")
              + " ms");
      var restored = ObjectStorageRestoreHttpTest.hashes(second);
      for (var log : List.of("memories.log", "sessions.log", "attachments.log", "erasures.log")) {
        assertThat(restored.get(log)).as(log).isEqualTo(written.get(log));
      }
      assertThat(ObjectStorageRestoreHttpTest.search(app, "floor-user", "bees on the roof"))
          .contains("Jordan keeps bees on the roof in Lisbon.");
    }
  }
}
