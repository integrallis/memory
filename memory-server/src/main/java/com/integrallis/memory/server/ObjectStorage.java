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

import com.integrallis.memory.store.vectors.ObjectStoreFloor;
import com.integrallis.vectors.storage.backend.LocalFileStorageBackend;
import com.integrallis.vectors.storage.backend.S3StorageBackend;
import com.integrallis.vectors.storage.backend.StorageBackend;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * {@code memory.server.storage.*}: the object-store durable floor (#61).
 *
 * <p>Off ({@code backend=none}) by default. With a backend, the records, sessions, attachments,
 * erasure ledger and (with {@code memory.server.index=vectors}) the vector collection keep their
 * working copy in {@code memory.server.data-dir} and ship to the bucket as generations committed by
 * a conditional put of a manifest ({@link ObjectStoreFloor}); a server started with an empty data
 * directory restores the scope from the bucket alone.
 *
 * <p><b>Credentials never pass through a property.</b> S3 (and S3-compatible endpoints such as
 * MinIO and R2) resolve them from the AWS SDK's default provider chain: the {@code
 * AWS_ACCESS_KEY_ID}/{@code AWS_SECRET_ACCESS_KEY} environment, the {@code aws.accessKeyId} system
 * property, {@code ~/.aws/credentials}, an instance or container role. Nothing here reads, logs or
 * reports one; {@link Settings#describe()} carries locations only.
 */
@Configuration(proxyBeanMethods = false)
public class ObjectStorage {

  /** Every value {@code memory.server.storage.backend} accepts. */
  public static final List<String> BACKENDS = List.of("none", "s3", "local-file", "azure");

  /**
   * The storage settings as typed.
   *
   * @param backend {@code none}, {@code s3}, {@code local-file} or {@code azure}
   * @param bucket the S3 bucket (or Azure container)
   * @param prefix the key prefix this server's scope lives under
   * @param endpoint an S3-compatible endpoint (MinIO, R2); blank for AWS
   * @param region the S3 region
   * @param path the root directory of a {@code local-file} backend
   * @param commitInterval how often the floor group-commits
   * @param retainGenerations how many generations the bucket keeps for point-in-time reads
   * @param maxLag how far behind the bucket may fall before readiness reports DOWN
   * @param incrementalVectors whether vectors use immutable chunks with floor-controlled retention
   * @param groupVectorCommits whether local vector writes share the floor's checkpoint boundary
   */
  public record Settings(
      String backend,
      String bucket,
      String prefix,
      String endpoint,
      String region,
      String path,
      Duration commitInterval,
      int retainGenerations,
      Duration maxLag,
      boolean incrementalVectors,
      boolean groupVectorCommits) {

    /** Source-compatible settings with a vector generation for each write. */
    public Settings(
        String backend,
        String bucket,
        String prefix,
        String endpoint,
        String region,
        String path,
        Duration commitInterval,
        int retainGenerations,
        Duration maxLag,
        boolean incrementalVectors) {
      this(
          backend,
          bucket,
          prefix,
          endpoint,
          region,
          path,
          commitInterval,
          retainGenerations,
          maxLag,
          incrementalVectors,
          false);
    }

    /** Source-compatible settings constructor using legacy full-file vector shipping. */
    public Settings(
        String backend,
        String bucket,
        String prefix,
        String endpoint,
        String region,
        String path,
        Duration commitInterval,
        int retainGenerations,
        Duration maxLag) {
      this(
          backend,
          bucket,
          prefix,
          endpoint,
          region,
          path,
          commitInterval,
          retainGenerations,
          maxLag,
          false);
    }

    /** The default: no backend. */
    public static Settings none() {
      return new Settings(
          "none", "", "memory/", "", "", "", Duration.ofSeconds(1), 2, Duration.ofSeconds(5));
    }

    /** Whether a backend is configured. */
    public boolean enabled() {
      return !"none".equals(backend);
    }

    /** The settings, for {@code /api/v1/config}: locations only, never a credential. */
    public Map<String, String> describe() {
      var out = new LinkedHashMap<String, String>();
      out.put("backend", backend);
      out.put("bucket", bucket);
      out.put("endpoint", redacted(endpoint));
      out.put("region", region);
      out.put("path", path);
      out.put("maxLag", maxLag.toString());
      return out;
    }

    /**
     * {@code endpoint} with any user information replaced by {@code ***}: a URL like {@code
     * http://key:secret@minio:9000} is accepted (the AWS SDK ignores the user part; credentials
     * come from its provider chain) but never reported or logged as typed.
     */
    static String redacted(String endpoint) {
      if (endpoint == null || endpoint.isBlank()) {
        return endpoint;
      }
      var at = endpoint.indexOf('@');
      var scheme = endpoint.indexOf("://");
      var slash = endpoint.indexOf('/', scheme < 0 ? 0 : scheme + 3);
      if (at < 0 || (slash >= 0 && at > slash)) {
        return endpoint;
      }
      var start = scheme < 0 ? 0 : scheme + 3;
      return endpoint.substring(0, start) + "***" + endpoint.substring(at);
    }
  }

  @Bean
  Settings objectStorageSettings(
      @Value("${memory.server.storage.backend:none}") String backend,
      @Value("${memory.server.storage.bucket:}") String bucket,
      @Value("${memory.server.storage.prefix:memory/}") String prefix,
      @Value("${memory.server.storage.endpoint:}") String endpoint,
      @Value("${memory.server.storage.region:}") String region,
      @Value("${memory.server.storage.path:}") String path,
      @Value("${memory.server.storage.commit-interval:PT1S}") String commitInterval,
      @Value("${memory.server.storage.retain-generations:2}") int retainGenerations,
      @Value("${memory.server.storage.max-lag:}") String maxLag,
      @Value("${memory.server.storage.incremental-vectors:false}") boolean incrementalVectors,
      @Value("${memory.server.storage.group-vector-commits:false}") boolean groupVectorCommits) {
    var kind = backend == null || backend.isBlank() ? "none" : backend.trim();
    if (!BACKENDS.contains(kind)) {
      throw new IllegalArgumentException(
          "unknown memory.server.storage.backend '" + kind + "' — expected one of " + BACKENDS);
    }
    var interval = Duration.parse(commitInterval);
    return new Settings(
        kind,
        bucket,
        prefix,
        endpoint,
        region,
        path,
        interval,
        retainGenerations,
        maxLag == null || maxLag.isBlank()
            ? (interval.isZero() || interval.isNegative()
                ? Duration.ofSeconds(5)
                : interval.multipliedBy(5))
            : Duration.parse(maxLag),
        incrementalVectors,
        groupVectorCommits);
  }

  /**
   * Opens the floor {@code settings} name, its working copy in {@code dataDir}, which the server's
   * directory lease already holds.
   *
   * @param ledgerFile the erasure ledger's local file
   * @throws IllegalStateException if the settings are incomplete or name a backend this build
   *     cannot open
   */
  static ObjectStoreFloor open(Settings settings, String dataDir, Path ledgerFile) {
    if (dataDir == null || dataDir.isBlank()) {
      throw new IllegalStateException(
          "memory.server.storage.backend="
              + settings.backend()
              + " needs memory.server.data-dir: the object store is the durable floor, and the"
              + " data directory is its local working copy");
    }
    var backend = backend(settings);
    return ObjectStoreFloor.builder(backend, settings.prefix(), Path.of(dataDir).toAbsolutePath())
        .commitInterval(settings.commitInterval())
        .retainGenerations(settings.retainGenerations())
        .incrementalVectors(settings.incrementalVectors())
        .groupVectorCommits(settings.groupVectorCommits())
        .ledgerFile(ledgerFile)
        .lockLocalCache(false)
        .ownsBackend(true)
        .backendName(settings.backend())
        .open();
  }

  /**
   * Readiness for the floor (#61): DOWN while the bucket is further behind the local logs than
   * {@code memory.server.storage.max-lag}, so an orchestrator stops sending writes a lost disk
   * would lose; UP otherwise, and always UP without a floor. Part of the readiness group
   * (application.yml).
   */
  @Bean("objectStorageFloor")
  org.springframework.boot.health.contributor.HealthIndicator objectStorageFloorHealth(
      org.springframework.beans.factory.ObjectProvider<com.integrallis.memory.facade.Memory> memory,
      Settings settings) {
    return () -> {
      var serving = memory.getIfAvailable();
      var floor =
          serving == null
              ? java.util.Optional.<com.integrallis.memory.api.store.DurableStorage>empty()
              : serving.durableStorage();
      if (floor.isEmpty() || !(floor.get() instanceof ObjectStoreFloor objectStore)) {
        return org.springframework.boot.health.contributor.Health.up().build();
      }
      var lag = objectStore.lag();
      var builder =
          lag.compareTo(settings.maxLag()) > 0
              ? org.springframework.boot.health.contributor.Health.down()
              : org.springframework.boot.health.contributor.Health.up();
      return builder
          .withDetail("lagMillis", lag.toMillis())
          .withDetail("maxLagMillis", settings.maxLag().toMillis())
          .build();
    };
  }

  static StorageBackend backend(Settings settings) {
    return switch (settings.backend()) {
      case "s3" -> s3(settings);
      case "local-file" -> {
        if (settings.path() == null || settings.path().isBlank()) {
          throw new IllegalStateException(
              "memory.server.storage.backend=local-file needs memory.server.storage.path");
        }
        try {
          yield new LocalFileStorageBackend(Path.of(settings.path()));
        } catch (IOException e) {
          throw new UncheckedIOException("cannot open " + settings.path(), e);
        }
      }
      case "azure" ->
          // Vectors supplies an Azure backend, but this server does not wire its SDK/client yet.
          throw new IllegalStateException(
              "memory.server.storage.backend=azure is not wired by this server."
                  + " Use s3 (any S3-compatible endpoint) or local-file.");
      default -> throw new IllegalStateException("no backend for " + settings.backend());
    };
  }

  /** S3 or an S3-compatible endpoint, credentials from the SDK's default provider chain only. */
  private static StorageBackend s3(Settings settings) {
    if (settings.bucket() == null || settings.bucket().isBlank()) {
      throw new IllegalStateException(
          "memory.server.storage.backend=s3 needs memory.server.storage.bucket");
    }
    if (settings.region() == null || settings.region().isBlank()) {
      throw new IllegalStateException(
          "memory.server.storage.backend=s3 needs memory.server.storage.region");
    }
    var client =
        software.amazon.awssdk.services.s3.S3Client.builder()
            .region(software.amazon.awssdk.regions.Region.of(settings.region()));
    if (settings.endpoint() != null && !settings.endpoint().isBlank()) {
      // MinIO and most S3-compatible stores serve buckets by path, not virtual host.
      client.endpointOverride(URI.create(settings.endpoint())).forcePathStyle(true);
    }
    return new S3StorageBackend(client.build(), settings.bucket());
  }
}
