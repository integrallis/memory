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
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.io.TempDir;

/** The erasure certificate must agree with the incremental bucket's retained bytes. */
class IncrementalStorageErasureHttpTest {
  private static final String ERASED = "Copperwing339 keeps an alpaca called Saffron82";
  private static final String KEPT = "Silverfin339 keeps a tortoise called Marigold61";
  private static final Map<String, String> APPROVAL =
      Map.of("X-Erasure-Credential", "correct-horse");

  @TempDir Path directory;

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({"true,false", "true,true", "false,true"})
  void purgedCertificateRemovesBucketBytesAndColdRestorePreservesTheOtherSubject(
      boolean incremental, boolean grouped) throws Exception {
    var data = directory.resolve("data");
    var bucket = directory.resolve("bucket");
    var settings =
        new String[] {
          "--memory.server.storage.backend=local-file",
          "--memory.server.storage.path=" + bucket,
          "--memory.server.storage.prefix=incremental-erasure/",
          "--memory.server.storage.incremental-vectors=" + incremental,
          "--memory.server.storage.group-vector-commits=" + grouped,
          "--memory.server.storage.retain-generations=5",
          "--memory.server.storage.commit-interval=PT0.2S",
          "--memory.server.erasure.enabled=true",
          "--memory.server.erasure.shared-secret=correct-horse",
          "--memory.server.erasure.purge-window=PT1H",
          "--memory.server.erasure.purge-margin=PT0S"
        };
    try (var app = ObjectStorageRestoreHttpTest.boot(data, settings)) {
      assertThat(ObjectStorageRestoreHttpTest.config(app))
          .containsEntry("storage.vectorShipping", incremental ? "incremental" : "full")
          .containsEntry("storage.vectorCommit", grouped ? "grouped" : "each-write");
      for (var record : Map.of("erased", ERASED, "kept", KEPT).entrySet()) {
        var response =
            ObjectStorageRestoreHttpTest.send(
                app,
                "POST",
                "/api/v1/memories",
                Map.of(
                    "userId",
                    record.getKey(),
                    "memoryType",
                    "semantic",
                    "authority",
                    "HUMAN",
                    "text",
                    record.getValue()));
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
      }
      ((ObjectStoreFloor) app.getBean(Memory.class).durableStorage().orElseThrow()).commit();
      assertThat(DiskScan.find(data, ERASED)).as("local positive control").isNotEmpty();
      assertThat(DiskScan.find(bucket, ERASED)).as("bucket positive control").isNotEmpty();
      var response =
          ObjectStorageRestoreHttpTest.send(
              app,
              "POST",
              "/api/v1/admin/erasure",
              Map.of(
                  "tenantId", "default",
                  "subjectId", "erased",
                  "requestId", "DSAR-INCREMENTAL-339",
                  "issuedBy", "ignored-caller-claim",
                  "confirmSegment", "default/erased",
                  "dryRun", false),
              APPROVAL);
      assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
      assertThat(response.body()).contains("\"purgeStatus\":\"PENDING\"");
      assertThat(DiskScan.find(bucket, ERASED)).as("retained history before purge").isNotEmpty();
      assertThat(ObjectStorageRestoreHttpTest.search(app, "erased", "alpaca"))
          .doesNotContain(ERASED);

      assertThat(app.getBean(Memory.class).erasurePurge().runNow()).hasSize(1);
      var status =
          ObjectStorageRestoreHttpTest.send(
              app,
              "GET",
              "/api/v1/admin/erasure/DSAR-INCREMENTAL-339?tenantId=default&subjectId=erased",
              null,
              APPROVAL);
      assertThat(status.statusCode()).as(status.body()).isEqualTo(200);
      assertThat(status.body()).contains("\"purgeStatus\":\"PURGED\"");
      assertThat(DiskScan.find(data, ERASED)).isEmpty();
      assertThat(DiskScan.find(bucket, ERASED)).isEmpty();
      assertThat(DiskScan.find(bucket, KEPT)).as("retained subject survives purge").isNotEmpty();
    }
    try (var restored =
        ObjectStorageRestoreHttpTest.boot(directory.resolve("restored"), settings)) {
      assertThat(ObjectStorageRestoreHttpTest.config(restored))
          .containsEntry("storage.restoredFromBucket", "true");
      assertThat(ObjectStorageRestoreHttpTest.search(restored, "kept", KEPT)).contains(KEPT);
      assertThat(ObjectStorageRestoreHttpTest.search(restored, "erased", "alpaca"))
          .doesNotContain(ERASED);
      assertThat(restored.getBean(Memory.class).erasurePurge().pending()).isEmpty();
    }
  }
}
