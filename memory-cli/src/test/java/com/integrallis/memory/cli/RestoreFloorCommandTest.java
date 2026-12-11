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
package com.integrallis.memory.cli;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.store.vectors.ObjectStoreFloor;
import com.integrallis.vectors.storage.backend.HeapStorageBackend;
import com.integrallis.vectors.storage.backend.LocalFileStorageBackend;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * #61, the point-in-time read: a scope written through an object-store floor, then {@code memory
 * restore-floor} copies an older generation into an empty store, and {@code memory --store} recalls
 * from it as the scope stood then.
 */
class RestoreFloorCommandTest {

  @TempDir Path home;

  private static final MemoryScope JORDAN = MemoryScope.of("default", "jordan");
  private static final Principal JORDAN_SELF = Principal.user("jordan", "default");

  private static MemoryRecord note(Memory memory, String id, String text) {
    return MemoryRecord.create(
        id,
        JORDAN,
        "semantic",
        text,
        Map.of("subject", "jordan", "predicate", "note", "authority", "HUMAN"),
        java.time.Instant.now());
  }

  @Test
  void anOlderGenerationIsListedCopiedAndRecalledAsItStood() throws Exception {
    var bucket = home.resolve("bucket");
    var objects = new HeapStorageBackend();
    long older;
    var floor =
        ObjectStoreFloor.builder(objects, "scopes/jordan/", home.resolve("live"))
            .commitInterval(Duration.ZERO)
            .retainGenerations(5)
            .open();
    try (var memory =
        Memory.builder().embedder(new CliRun.BagOfWords()).persistentIn(floor).build()) {
      memory.remember(JORDAN_SELF, note(memory, "m1", "Jordan's dentist is Dr. Okafor."));
      older = floor.commit();
      memory.remember(JORDAN_SELF, note(memory, "m2", "Jordan's bike is a blue gravel bike."));
      floor.commit();
    }

    // Snapshot after the writers close: this tests CLI restore, not the old local backend's
    // concurrent listing/rename race (dependency upgrade tracked in #731).
    var files = new LocalFileStorageBackend(bucket);
    for (var key : objects.list("")) {
      files.put(key, objects.get(key));
    }

    var listed =
        CliRun.in(
            home,
            Map.of(),
            "restore-floor",
            "--bucket-path",
            bucket.toString(),
            "--prefix",
            "scopes/jordan/",
            "-o",
            "json");
    assertThat(listed.exit()).as(listed.err()).isZero();
    assertThat(listed.out()).contains("\"generations\"").contains(String.valueOf(older));

    var target = home.resolve("as-of");
    var copied =
        CliRun.in(
            home,
            Map.of(),
            "restore-floor",
            "--bucket-path",
            bucket.toString(),
            "--prefix",
            "scopes/jordan/",
            "--generation",
            String.valueOf(older),
            "--target",
            target.toString());
    assertThat(copied.exit()).as(copied.err()).isZero();

    var asOf =
        CliRun.in(
            home, Map.of(), "--store", target.toString(), "recall", "dentist bike", "-o", "json");
    assertThat(asOf.exit()).as(asOf.err()).isZero();
    assertThat(asOf.out()).contains("Dr. Okafor").doesNotContain("gravel bike");

    var missing =
        CliRun.in(
            home,
            Map.of(),
            "restore-floor",
            "--bucket-path",
            bucket.toString(),
            "--prefix",
            "scopes/jordan/",
            "--generation",
            "999",
            "--target",
            home.resolve("nowhere").toString());
    assertThat(missing.exit()).isEqualTo(ExitCode.USAGE.code());
    assertThat(missing.err()).contains("does not retain generation 999");
  }
}
