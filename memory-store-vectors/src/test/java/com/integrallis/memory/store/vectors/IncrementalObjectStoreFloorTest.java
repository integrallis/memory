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
package com.integrallis.memory.store.vectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.vectors.db.GenerationSync;
import com.integrallis.vectors.storage.backend.HeapStorageBackend;
import com.integrallis.vectors.storage.backend.LocalFileStorageBackend;
import com.integrallis.vectors.storage.backend.StorageBackend;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class IncrementalObjectStoreFloorTest {
  private static final String PREFIX = "scope/";
  private static final String VECTORS = PREFIX + "vectors/";
  private static final String RECIPES = VECTORS + "replication-v1/generations/";
  private static final MemoryScope SCOPE = MemoryScope.of("tenant", "person");
  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          return new float[] {1, 0, 0};
        }

        @Override
        public int dimension() {
          return 3;
        }
      };
  @TempDir Path directory;

  @ParameterizedTest
  @CsvSource({"false, false", "true, false", "false, true", "true, true"})
  void recoveryDoesNotAdoptAnUploadThatLandsAfterOpening(boolean incremental, boolean grouped)
      throws Exception {
    var backend = new ObjectStoreFloorFaultsTest.Faults(new HeapStorageBackend());
    long abandonedUpload;
    try (var original = floor(backend, "late-original", incremental).open()) {
      var index = (VectorCollectionIndex) original.vectorIndex(EMBEDDER).orElseThrow();
      put(original, index, "committed", "committed record");
      awaitShipped(backend, index);
      original.commit();
      backend.applyNextVectorCurrentLate = true;
      put(original, index, "orphan", "uncommitted record");
      abandonedUpload = index.storedGeneration();
      assertThat(backend.vectorCurrentDelayed.await(30, TimeUnit.SECONDS)).isTrue();
      original.abandon();
    }
    try (var restored =
            floor(backend, "late-restored", incremental).groupVectorCommits(grouped).open();
        var index = restored.vectorIndex(EMBEDDER).orElseThrow()) {
      assertThat(index.contains(SCOPE, "committed")).isTrue();
      assertThat(index.contains(SCOPE, "orphan")).isFalse();
      long committedFloor = restored.currentGeneration();
      backend.finishLateVectorCurrent();
      assertThat(restored.commit())
          .as("a delayed orphan publication is not this writer's vector snapshot")
          .isEqualTo(committedFloor);
      restored.sessionStore().put("session", "log-only commit after the delayed upload");
      restored.commit();
      try (var logs = floor(backend, "late-logs", incremental).open();
          var snapshot = logs.vectorIndex(EMBEDDER).orElseThrow()) {
        assertThat(logs.sessionStore().get("session"))
            .contains("log-only commit after the delayed upload");
        assertThat(snapshot.contains(SCOPE, "committed")).isTrue();
        assertThat(snapshot.contains(SCOPE, "orphan")).isFalse();
        closeStores(logs);
      }
      put(restored, (VectorCollectionIndex) index, "fresh", "new writer's record");
      if (!grouped) awaitShipped(backend, (VectorCollectionIndex) index);
      restored.commit();
      assertThat(((VectorCollectionIndex) index).storedGeneration()).isGreaterThan(abandonedUpload);
      closeStores(restored);
    }
    try (var last = floor(backend, "late-last", incremental).open();
        var index = last.vectorIndex(EMBEDDER).orElseThrow()) {
      assertThat(index.contains(SCOPE, "committed")).isTrue();
      assertThat(index.contains(SCOPE, "orphan")).isFalse();
      assertThat(index.contains(SCOPE, "fresh")).isTrue();
      assertThat(last.documentStore().get("fresh")).contains("new writer's record");
      closeStores(last);
    }
  }

  @ParameterizedTest
  @CsvSource({"false, false", "true, false", "false, true", "true, true"})
  void logsOnlyRecoveryDoesNotAdoptALateUpload(boolean incremental, boolean grouped)
      throws Exception {
    var backend = new ObjectStoreFloorFaultsTest.Faults(new HeapStorageBackend());
    try (var original = floor(backend, "logs-original", incremental).open()) {
      var index = (VectorCollectionIndex) original.vectorIndex(EMBEDDER).orElseThrow();
      put(original, index, "committed", "committed record");
      original.commit();
      backend.applyNextVectorCurrentLate = true;
      put(original, index, "orphan", "uncommitted record");
      assertThat(backend.vectorCurrentDelayed.await(30, TimeUnit.SECONDS)).isTrue();
      original.abandon();
    }
    try (var logs =
        floor(backend, "logs-recovered", incremental).groupVectorCommits(grouped).open()) {
      long committed = logs.currentGeneration();
      backend.finishLateVectorCurrent();
      assertThat(logs.commit()).isEqualTo(committed);
      logs.sessionStore().put("session", "log-only recovery");
      logs.commit();
      closeStores(logs);
    }
    try (var cold = floor(backend, "logs-cold", incremental).open();
        var index = cold.vectorIndex(EMBEDDER).orElseThrow()) {
      assertThat(cold.sessionStore().get("session")).contains("log-only recovery");
      assertThat(index.contains(SCOPE, "committed")).isTrue();
      assertThat(index.contains(SCOPE, "orphan")).isFalse();
      closeStores(cold);
    }
  }

  @ParameterizedTest
  @CsvSource({"false, false", "true, false", "false, true", "true, true"})
  void laggingDescriptorSurvivesUploadsAndColdRecoveryResumesBeyondThem(
      boolean localFile, boolean incremental) throws Exception {
    StorageBackend backend = backend(localFile);
    long uploaded;
    try (var original = floor(backend, "original", incremental).open()) {
      var index = (VectorCollectionIndex) original.vectorIndex(EMBEDDER).orElseThrow();
      put(original, index, "committed", "committed record");
      awaitShipped(backend, index);
      original.commit();
      for (int i = 0; i < 6; i++) {
        put(original, index, "orphan-" + i, "uncommitted record " + i);
        awaitShipped(backend, index);
      }
      uploaded = GenerationSync.currentGeneration(backend, VECTORS);
      assertThat(backend.list(RECIPES)).hasSize(incremental ? 7 : 0);
      original.abandon(); // No final floor commit: the local working directory is then lost.
    }
    try (var logsOnly = floor(backend, "logs-only", incremental).open()) {
      long committedFloor = logsOnly.currentGeneration();
      assertThat(logsOnly.commit())
          .as("a floor without an open index must not adopt orphan uploads")
          .isEqualTo(committedFloor);
      logsOnly.sessionStore().put("logs-only", "a committed session after recovery");
      assertThat(logsOnly.commit()).isGreaterThan(committedFloor);
      closeStores(logsOnly);
    }
    try (var restored = floor(backend, "restored", incremental).open();
        var index = (VectorCollectionIndex) restored.vectorIndex(EMBEDDER).orElseThrow()) {
      assertThat(index.contains(SCOPE, "committed")).isTrue();
      assertThat(index.contains(SCOPE, "orphan-0")).isFalse();
      assertThat(restored.documentStore().get("orphan-0")).isEmpty();
      assertThat(restored.sessionStore().get("logs-only"))
          .contains("a committed session after recovery");
      long committedFloor = restored.currentGeneration();
      assertThat(restored.commit())
          .as("do not adopt orphan vector uploads")
          .isEqualTo(committedFloor);
      restored.sessionStore().put("with-index", "log-only commit with an open index");
      restored.commit();
      closeStores(restored);
    }
    try (var continued = floor(backend, "continued", incremental).open();
        var index = (VectorCollectionIndex) continued.vectorIndex(EMBEDDER).orElseThrow()) {
      assertThat(index.contains(SCOPE, "committed")).isTrue();
      assertThat(index.contains(SCOPE, "orphan-0")).isFalse();
      assertThat(continued.documentStore().get("orphan-0")).isEmpty();
      assertThat(continued.sessionStore().get("with-index"))
          .contains("log-only commit with an open index");
      put(continued, index, "fresh", "fresh after recovery");
      assertThat(index.storedGeneration()).isGreaterThan(uploaded);
      awaitShipped(backend, index);
      continued.commit();
      continued.sessionStore().put("advance", "retire the old floor descriptor");
      continued.commit();
      assertThat(backend.list(RECIPES)).hasSize(incremental ? 1 : 0);
      closeStores(continued);
    }
    try (var last = floor(backend, "last", incremental).open();
        var index = last.vectorIndex(EMBEDDER).orElseThrow()) {
      assertThat(index.contains(SCOPE, "fresh")).isTrue();
      assertThat(index.contains(SCOPE, "orphan-0")).isFalse();
      assertThat(last.describe())
          .containsEntry("vectorShipping", incremental ? "incremental" : "full");
      closeStores(last);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void purgeRemovesErasedContentFromAllRetainedRecipesAndChunks(boolean localFile)
      throws Exception {
    StorageBackend backend = backend(localFile);
    String secret = "unique erased content 339-remote-chunk-secret";
    try (var floor = floor(backend, "working", true).retainGenerations(5).open();
        var index = (VectorCollectionIndex) floor.vectorIndex(EMBEDDER).orElseThrow()) {
      put(floor, index, "secret", secret);
      put(floor, index, "keep", "retained content");
      awaitShipped(backend, index);
      floor.commit();
      assertThat(anyObjectContains(backend, secret)).isTrue();
      floor.documentStore().delete("secret");
      index.delete(SCOPE, "secret");
      index.commit();
      awaitShipped(backend, index);
      floor.commit();
      assertThat(anyObjectContains(backend, secret)).isTrue();
      floor.documentStore().compact();
      index.compact();
      floor.purgeHistory();
      assertThat(backend.list(RECIPES)).hasSize(1);
      assertThat(anyObjectContains(backend, secret)).isFalse();
      assertThat(index.contains(SCOPE, "keep")).isTrue();
      closeStores(floor);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void refusesFormatChangesBeforeWritingToTheNewWorkingDirectory(boolean incremental)
      throws Exception {
    var backend = new HeapStorageBackend();
    try (var first = floor(backend, "first", incremental).open();
        var index = (VectorCollectionIndex) first.vectorIndex(EMBEDDER).orElseThrow()) {
      put(first, index, "record", "existing format");
      awaitShipped(backend, index);
      first.commit();
      closeStores(first);
    }
    byte[] before = backend.get(VECTORS + "CURRENT");
    var keys = backend.list(PREFIX);
    assertThatThrownBy(() -> floor(backend, "wrong", !incremental).open())
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("shipping mode differs");
    assertThat(Files.exists(directory.resolve("wrong"))).isFalse();
    assertThat(backend.get(VECTORS + "CURRENT")).isEqualTo(before);
    assertThat(backend.list(PREFIX)).containsExactlyElementsOf(keys);
  }

  private StorageBackend backend(boolean localFile) throws IOException {
    return localFile
        ? new LocalFileStorageBackend(directory.resolve("bucket"))
        : new HeapStorageBackend();
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void formatRefusalClosesOnlyAnOwnedBackend(boolean owned) throws Exception {
    var backend = new ObjectStoreFloorFaultsTest.Faults(new HeapStorageBackend());
    backend.put(VECTORS + "CURRENT", new byte[Long.BYTES]);
    assertThatThrownBy(() -> floor(backend, "wrong", true).ownsBackend(owned).open())
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("shipping mode differs");
    assertThat(backend.closes).isEqualTo(owned ? 1 : 0);
    assertThat(Files.exists(directory.resolve("wrong"))).isFalse();
  }

  @Test
  void failedBackendCleanupDoesNotMaskFormatRefusal() throws Exception {
    var backend = new ObjectStoreFloorFaultsTest.Faults(new HeapStorageBackend());
    backend.put(VECTORS + "CURRENT", new byte[Long.BYTES]);
    backend.failClose = true;
    var failure = catchThrowable(() -> floor(backend, "wrong", true).ownsBackend(true).open());
    assertThat(failure)
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("shipping mode differs");
    assertThat(backend.closes).isEqualTo(1);
    assertThat(failure.getSuppressed()).hasSize(1);
    assertThat(failure.getSuppressed()[0])
        .isInstanceOf(IOException.class)
        .hasMessage("backend close failed");
  }

  private ObjectStoreFloor.Builder floor(StorageBackend backend, String name, boolean incremental) {
    return ObjectStoreFloor.builder(backend, PREFIX, directory.resolve(name))
        .commitInterval(Duration.ZERO)
        .incrementalVectors(incremental);
  }

  private static void put(
      ObjectStoreFloor floor, VectorCollectionIndex index, String id, String text) {
    floor.documentStore().put(id, text);
    index.upsert(
        MemoryRecord.create(id, SCOPE, MemoryType.SEMANTIC, text, Map.of(), Instant.EPOCH),
        new float[] {1, 0, 0});
    index.commit();
  }

  private static void awaitShipped(StorageBackend backend, VectorCollectionIndex index)
      throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
    while (GenerationSync.currentGeneration(backend, VECTORS) < index.storedGeneration()) {
      if (System.nanoTime() >= deadline) {
        throw new AssertionError("vector generation did not reach the backend");
      }
      Thread.sleep(10);
    }
  }

  private static boolean anyObjectContains(StorageBackend backend, String text) throws IOException {
    for (String key : backend.list(PREFIX)) {
      byte[] bytes = backend.get(key);
      if (bytes != null && new String(bytes, StandardCharsets.UTF_8).contains(text)) {
        return true;
      }
    }
    return false;
  }

  private static void closeStores(ObjectStoreFloor floor) {
    floor.documentStore().close();
    floor.sessionStore().close();
    floor.attachmentStore().close();
    floor.erasureLedger().close();
  }
}
