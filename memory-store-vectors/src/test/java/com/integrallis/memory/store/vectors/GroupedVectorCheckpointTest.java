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

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.inference.EmbedderIdentity;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.vectors.db.GenerationSync;
import com.integrallis.vectors.storage.backend.HeapStorageBackend;
import com.integrallis.vectors.storage.backend.StorageBackend;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class GroupedVectorCheckpointTest {
  private static final String PREFIX = "grouped/";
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
  @ValueSource(booleans = {false, true})
  void writesStayVisibleLocallyButShareOneFloorCheckpoint(boolean incremental) throws Exception {
    var backend = new HeapStorageBackend();
    try (var floor = builder(backend, "writer", incremental).open();
        var index = (VectorCollectionIndex) floor.vectorIndex(EMBEDDER).orElseThrow()) {
      write(floor, index, "base", "original");
      floor.commit();
      long seed = index.storedGeneration();
      for (int i = 0; i < 16; i++) {
        write(floor, index, "append-" + i, "new record " + i);
        assertThat(index.contains(SCOPE, "append-" + i)).isTrue();
        assertThat(index.storedGeneration())
            .as("ordinary writes must not publish generations")
            .isEqualTo(seed);
      }
      write(floor, index, "base", "replaced");
      floor.documentStore().delete("append-0");
      index.delete(SCOPE, "append-0");
      index.commit();
      assertThat(index.contains(SCOPE, "append-0")).isFalse();
      assertThat(GenerationSync.currentGeneration(backend, PREFIX + "vectors/")).isEqualTo(seed);
      floor.commit();
      assertThat(index.storedGeneration()).isEqualTo(seed + 1);
      assertThat(GenerationSync.currentGeneration(backend, PREFIX + "vectors/"))
          .isEqualTo(seed + 1);
      try (var cold = builder(backend, "cold", incremental).open();
          var restored = (VectorCollectionIndex) cold.vectorIndex(EMBEDDER).orElseThrow()) {
        assertThat(restored.size()).isEqualTo(16);
        assertThat(cold.documentStore().get("base")).contains("replaced");
        assertThat(restored.contains(SCOPE, "append-0")).isFalse();
        for (int i = 1; i < 16; i++) assertThat(restored.contains(SCOPE, "append-" + i)).isTrue();
        closeStores(cold);
      }
      closeStores(floor);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void emptyFloorAndIndexCloseDoNotAwaitAnUnshippedBootstrap(boolean incremental) throws Exception {
    var backend = new HeapStorageBackend();
    try (var floor = builder(backend, "empty", incremental).open();
        var index = (VectorCollectionIndex) floor.vectorIndex(EMBEDDER).orElseThrow()) {
      floor.commit();
      assertThat(index.size()).isZero();
      assertThat(GenerationSync.currentGeneration(backend, PREFIX + "vectors/")).isEqualTo(-1);
      closeStores(floor);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void closingIndexBeforeFloorCheckpointsRecipeBoundTail(boolean incremental) {
    var backend = new HeapStorageBackend();
    var identified =
        new Embedder() {
          @Override
          public int dimension() {
            return 3;
          }

          @Override
          public float[] embed(String text) {
            return EMBEDDER.embed(text);
          }

          @Override
          public Optional<EmbedderIdentity> identity() {
            return Optional.of(EmbedderIdentity.ofCoordinate("test:grouped:1"));
          }
        };
    try (var floor = builder(backend, "writer", incremental).open();
        var index = (VectorCollectionIndex) floor.vectorIndex(identified).orElseThrow()) {
      write(floor, index, "base", "base");
      floor.commit();
      write(floor, index, "tail", "persisted by close");
      assertThat(Files.exists(directory.resolve("writer/vectors/" + WriteLog.FILE))).isTrue();
      closeStores(floor);
    }
    try (var floor = builder(backend, "cold", incremental).open();
        var index = (VectorCollectionIndex) floor.vectorIndex(identified).orElseThrow()) {
      assertThat(floor.documentStore().get("tail")).contains("persisted by close");
      assertThat(index.contains(SCOPE, "tail")).isTrue();
      assertThat(index.size()).isEqualTo(2);
      closeStores(floor);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void recoveryDoesNotAdoptOrOverwriteAnOrphanUpload(boolean incremental) throws Exception {
    var backend = new HeapStorageBackend();
    long uploaded;
    try (var floor = builder(backend, "writer", incremental).open()) {
      var index = (VectorCollectionIndex) floor.vectorIndex(EMBEDDER).orElseThrow();
      write(floor, index, "base", "committed");
      floor.commit();
      write(floor, index, "orphan", "not committed remotely");
      // Index close ships the tail, but abandoning never publishes a floor descriptor for it.
      floor.abandon();
      uploaded = GenerationSync.currentGeneration(backend, PREFIX + "vectors/");
    }
    try (var floor = builder(backend, "cold", incremental).open();
        var index = (VectorCollectionIndex) floor.vectorIndex(EMBEDDER).orElseThrow()) {
      assertThat(index.contains(SCOPE, "orphan")).isFalse();
      long committed = floor.currentGeneration();
      assertThat(floor.commit()).isEqualTo(committed);
      write(floor, index, "fresh", "after restore");
      floor.commit();
      assertThat(index.storedGeneration()).isGreaterThan(uploaded);
      closeStores(floor);
    }
    try (var floor = builder(backend, "second-cold", incremental).open();
        var index = (VectorCollectionIndex) floor.vectorIndex(EMBEDDER).orElseThrow()) {
      assertThat(index.contains(SCOPE, "orphan")).isFalse();
      assertThat(index.contains(SCOPE, "fresh")).isTrue();
      closeStores(floor);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void floorWaitsForVectorUploadAndAnInterruptedWaitCannotPublish(boolean incremental)
      throws Exception {
    var backend = new GatedBackend();
    try (var floor = builder(backend, "writer", incremental).open();
        var index = (VectorCollectionIndex) floor.vectorIndex(EMBEDDER).orElseThrow()) {
      write(floor, index, "base", "base");
      floor.commit();
      byte[] manifest = backend.get(PREFIX + "MANIFEST");
      write(floor, index, "tail", "must wait for upload");
      backend.block = true;
      try (var executor = Executors.newSingleThreadExecutor()) {
        var pending = executor.submit(floor::commit);
        try {
          assertThat(backend.entered.await(10, TimeUnit.SECONDS)).isTrue();
          assertThatThrownBy(() -> pending.get(100, TimeUnit.MILLISECONDS))
              .isInstanceOf(TimeoutException.class);
          assertThat(backend.get(PREFIX + "MANIFEST")).isEqualTo(manifest);
          assertThat(pending.cancel(true)).isTrue();
          executor.shutdown();
          assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
          assertThat(backend.get(PREFIX + "MANIFEST")).isEqualTo(manifest);
        } finally {
          backend.release.countDown();
        }
      }
      floor.commit();
      try (var restored = builder(backend, "cold", incremental).open();
          var restoredIndex = restored.vectorIndex(EMBEDDER).orElseThrow()) {
        assertThat(restoredIndex.contains(SCOPE, "tail")).isTrue();
        assertThat(restored.documentStore().get("tail")).contains("must wait for upload");
        closeStores(restored);
      }
      closeStores(floor);
    }
  }

  private static final class GatedBackend implements StorageBackend {
    private final StorageBackend delegate = new HeapStorageBackend();
    private final CountDownLatch entered = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);
    private volatile boolean block;
    private volatile boolean blockAfterPublication;
    private volatile boolean failUpload;
    private final CountDownLatch failed = new CountDownLatch(1);

    @Override
    public void put(String key, byte[] value) throws IOException {
      beforePut(key);
      delegate.put(key, value);
    }

    private void beforePut(String key) throws IOException {
      if (failUpload && key.equals(PREFIX + "vectors/CURRENT")) {
        failed.countDown();
        throw new IOException("injected checkpoint upload failure");
      }
      if (block && key.equals(PREFIX + "vectors/CURRENT")) {
        entered.countDown();
        try {
          if (!release.await(10, TimeUnit.SECONDS))
            throw new IOException("test upload gate timed out");
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw new IOException(e);
        }
      }
    }

    @Override
    public byte[] get(String key) throws IOException {
      return delegate.get(key);
    }

    @Override
    public StoredValue getWithEtag(String key) throws IOException {
      return delegate.getWithEtag(key);
    }

    @Override
    public byte[] getRange(String key, long offset, int length) throws IOException {
      return delegate.getRange(key, offset, length);
    }

    @Override
    public List<String> list(String prefix) throws IOException {
      return delegate.list(prefix);
    }

    @Override
    public void delete(String key) throws IOException {
      delegate.delete(key);
    }

    @Override
    public ConditionalPutResult conditionalPut(String key, byte[] value, String etag)
        throws IOException {
      beforePut(key);
      var result = delegate.conditionalPut(key, value, etag);
      if (blockAfterPublication && key.equals(PREFIX + "vectors/CURRENT")) {
        entered.countDown();
        try {
          if (!release.await(10, TimeUnit.SECONDS))
            throw new IOException("test publication confirmation gate timed out");
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw new IOException(e);
        }
      }
      return result;
    }
  }

  @ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({
    "false, false",
    "true, false",
    "false, true",
    "true, true"
  })
  void floorWaitsForConfirmationEvenAfterTheRemotePointerIsVisible(
      boolean incremental, boolean grouped) throws Exception {
    var backend = new GatedBackend();
    try (var floor =
            builder(backend, "confirmation", incremental).groupVectorCommits(grouped).open();
        var index = (VectorCollectionIndex) floor.vectorIndex(EMBEDDER).orElseThrow();
        var executor = Executors.newSingleThreadExecutor()) {
      write(floor, index, "base", "base record");
      floor.commit();
      byte[] committed = backend.get(PREFIX + "MANIFEST");
      backend.blockAfterPublication = true;
      write(floor, index, "tail", "await this producer's confirmation");
      var committing = executor.submit(floor::commit);
      try {
        assertThat(backend.entered.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(GenerationSync.currentGeneration(backend, PREFIX + "vectors/"))
            .isEqualTo(index.storedGeneration());
        assertThatThrownBy(() -> committing.get(200, TimeUnit.MILLISECONDS))
            .isInstanceOf(java.util.concurrent.TimeoutException.class);
        assertThat(backend.get(PREFIX + "MANIFEST")).isEqualTo(committed);
      } finally {
        backend.blockAfterPublication = false;
        backend.release.countDown();
      }
      committing.get(5, TimeUnit.SECONDS);
      try (var cold = builder(backend, "confirmation-cold", incremental).open();
          var restored = cold.vectorIndex(EMBEDDER).orElseThrow()) {
        assertThat(restored.contains(SCOPE, "tail")).isTrue();
        assertThat(cold.documentStore().get("tail")).contains("await this producer's confirmation");
        closeStores(cold);
      }
      closeStores(floor);
    }
  }

  @ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({
    "false,false",
    "true,false",
    "false,true",
    "true,true"
  })
  void failedUploadCanBeRetriedWithoutAnotherWrite(boolean incremental, boolean grouped)
      throws Exception {
    var backend = new GatedBackend();
    var floor = builder(backend, "writer", incremental).groupVectorCommits(grouped).open();
    var index = (VectorCollectionIndex) floor.vectorIndex(EMBEDDER).orElseThrow();
    try {
      write(floor, index, "base", "base");
      floor.commit();
      byte[] manifest = backend.get(PREFIX + "MANIFEST");
      backend.failUpload = true;
      write(floor, index, "tail", "retry this checkpoint");
      long before = index.storedGeneration();
      try (var executor = Executors.newSingleThreadExecutor()) {
        var failed = executor.submit(floor::commit);
        try {
          assertThat(backend.failed.await(10, TimeUnit.SECONDS)).isTrue();
          assertThatThrownBy(() -> failed.get(5, TimeUnit.SECONDS))
              .isInstanceOf(java.util.concurrent.ExecutionException.class)
              .hasCauseInstanceOf(IllegalStateException.class)
              .hasStackTraceContaining("failed to upload");
          executor.shutdown();
          assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
          assertThat(backend.get(PREFIX + "MANIFEST")).isEqualTo(manifest);
        } finally {
          failed.cancel(true);
        }
      }
      backend.failUpload = false;
      try (var executor = Executors.newSingleThreadExecutor()) {
        var retried = executor.submit(floor::commit);
        try {
          retried.get(5, TimeUnit.SECONDS);
        } finally {
          retried.cancel(true);
        }
      }
      assertThat(index.storedGeneration()).isEqualTo(before + (grouped ? 1 : 0));
      try (var cold = builder(backend, "cold", incremental).open();
          var restored = cold.vectorIndex(EMBEDDER).orElseThrow()) {
        assertThat(restored.contains(SCOPE, "tail")).isTrue();
        assertThat(cold.documentStore().get("tail")).contains("retry this checkpoint");
        closeStores(cold);
      }
    } finally {
      backend.failUpload = false;
      floor.abandon();
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void aNewerFailedCheckpointReleasesWaitersForTheOlderFailure(boolean incremental)
      throws Exception {
    var backend = new GatedBackend();
    var floor = builder(backend, "writer", incremental).open();
    var index = (VectorCollectionIndex) floor.vectorIndex(EMBEDDER).orElseThrow();
    try {
      write(floor, index, "base", "retained");
      floor.commit();
      long confirmed = index.confirmedShippedGeneration();
      backend.failUpload = true;
      write(floor, index, "tail", "will be erased");
      long older = index.checkpointForFloor();
      awaitCheckpointFinished(index, older);

      // An erasure can publish a new local generation while the floor waits on the previous
      // upload. Neither failed upload can satisfy that waiter, but the next floor attempt must
      // be able to retry the latest generation as soon as storage recovers.
      floor.documentStore().delete("tail");
      index.delete(SCOPE, "tail");
      long newer = index.checkpointForFloor();
      assertThat(newer).isGreaterThan(older);
      awaitCheckpointFinished(index, newer);
      assertThat(index.confirmedShippedGeneration()).isEqualTo(confirmed);
      assertThat(index.checkpointUploadFinished(older))
          .as("a superseded failed checkpoint must not wait for the full upload timeout")
          .isTrue();
      assertThat(index.checkpointUploadFinished(newer + 1)).isFalse();

      backend.failUpload = false;
      floor.commit();
      try (var cold = builder(backend, "cold", incremental).open();
          var restored = cold.vectorIndex(EMBEDDER).orElseThrow()) {
        assertThat(restored.contains(SCOPE, "base")).isTrue();
        assertThat(restored.contains(SCOPE, "tail")).isFalse();
        assertThat(cold.documentStore().get("tail")).isEmpty();
        closeStores(cold);
      }
    } finally {
      backend.failUpload = false;
      floor.abandon();
    }
  }

  private static void awaitCheckpointFinished(VectorCollectionIndex index, long generation)
      throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (!index.checkpointUploadFinished(generation) && System.nanoTime() < deadline) {
      Thread.sleep(10);
    }
    assertThat(index.checkpointUploadFinished(generation)).isTrue();
  }

  private ObjectStoreFloor.Builder builder(
      StorageBackend backend, String name, boolean incremental) {
    return ObjectStoreFloor.builder(backend, PREFIX, directory.resolve(name))
        .commitInterval(Duration.ZERO)
        .retryWithBackoff(false)
        .incrementalVectors(incremental)
        .groupVectorCommits(true);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void failedFinalCheckpointCannotPublishAFloorWithAnIncompleteVectorTail(boolean incremental)
      throws Exception {
    var backend = new HeapStorageBackend();
    var floor = builder(backend, "writer", incremental).open();
    var index = (VectorCollectionIndex) floor.vectorIndex(EMBEDDER).orElseThrow();
    try {
      write(floor, index, "base", "committed base");
      floor.commit();
      byte[] manifest = backend.get(PREFIX + "MANIFEST");
      write(floor, index, "tail", "must not be remotely committed");
      var current = directory.resolve("writer/vectors/CURRENT");
      Files.delete(current);
      Files.createDirectory(current);
      Files.writeString(current.resolve("blocked"), "injected publication failure");
      assertThatThrownBy(index::close).isInstanceOf(RuntimeException.class);
      assertThatThrownBy(floor::commit)
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("vector checkpoint failed during close");
      closeStores(floor);
      assertThatThrownBy(floor::close)
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("vector checkpoint failed during close");
      assertThat(backend.get(PREFIX + "MANIFEST")).isEqualTo(manifest);
      try (var cold = builder(backend, "cold", incremental).open();
          var restored = cold.vectorIndex(EMBEDDER).orElseThrow()) {
        assertThat(restored.contains(SCOPE, "base")).isTrue();
        assertThat(restored.contains(SCOPE, "tail")).isFalse();
        assertThat(cold.documentStore().get("tail")).isEmpty();
        closeStores(cold);
      }
    } finally {
      floor.abandon();
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void historicalDescriptorKeepsItsVectorsAndPurgeRemovesErasedHistory(boolean incremental)
      throws Exception {
    var backend = new HeapStorageBackend();
    try (var floor = builder(backend, "writer", incremental).retainGenerations(5).open();
        var index = (VectorCollectionIndex) floor.vectorIndex(EMBEDDER).orElseThrow()) {
      write(floor, index, "secret", "grouped-339-erased-marker");
      write(floor, index, "keep", "retained subject");
      long oldFloor = floor.commit();
      long oldVectors = index.storedGeneration();
      floor.documentStore().delete("secret");
      index.delete(SCOPE, "secret");
      index.commit();
      floor.commit();
      var historical = directory.resolve("historical");
      var facts = ObjectStoreFloor.restoreAt(backend, PREFIX, oldFloor, historical);
      assertThat(facts.get("vectors")).isEqualTo(Long.toString(oldVectors));
      GenerationSync.pull(backend, PREFIX + "vectors/", historical.resolve("vectors"), oldVectors);
      try (var prior = VectorCollectionIndex.persistentIn(historical.resolve("vectors"), 3)) {
        assertThat(prior.contains(SCOPE, "secret")).isTrue();
        assertThat(prior.contains(SCOPE, "keep")).isTrue();
      }
      floor.documentStore().compact();
      index.compact();
      floor.purgeHistory();
      assertThat(Files.exists(directory.resolve("writer/vectors/" + WriteLog.FILE))).isFalse();
      for (var key : backend.list(PREFIX)) {
        assertThat(new String(backend.get(key), java.nio.charset.StandardCharsets.UTF_8))
            .as(key)
            .doesNotContain("grouped-339-erased-marker");
      }
      try (var cold = builder(backend, "cold", incremental).open();
          var restored = cold.vectorIndex(EMBEDDER).orElseThrow()) {
        assertThat(restored.contains(SCOPE, "secret")).isFalse();
        assertThat(restored.contains(SCOPE, "keep")).isTrue();
        closeStores(cold);
      }
      closeStores(floor);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void concurrentWriterAndFloorFlushPreserveTheFinalSnapshot(boolean incremental) throws Exception {
    var backend = new HeapStorageBackend();
    var floor = builder(backend, "writer", incremental).open();
    var index = (VectorCollectionIndex) floor.vectorIndex(EMBEDDER).orElseThrow();
    try {
      write(floor, index, "base", "base");
      floor.commit();
      try (var executor = Executors.newFixedThreadPool(2)) {
        var start = new CountDownLatch(1);
        var writer =
            executor.submit(
                () -> {
                  start.await();
                  for (int i = 0; i < 30; i++) write(floor, index, "row-" + i, "concurrent " + i);
                  return null;
                });
        var flusher =
            executor.submit(
                () -> {
                  start.await();
                  for (int i = 0; i < 10; i++) floor.commit();
                  return null;
                });
        start.countDown();
        writer.get(10, TimeUnit.SECONDS);
        flusher.get(10, TimeUnit.SECONDS);
        // The application's close order may overlap the final scheduled floor commit.
        var closingIndex = executor.submit(index::close);
        var flushing = executor.submit(floor::commit);
        closingIndex.get(10, TimeUnit.SECONDS);
        flushing.get(10, TimeUnit.SECONDS);
      }
      closeStores(floor);
      floor.close();
      try (var cold = builder(backend, "cold", incremental).open();
          var restored = cold.vectorIndex(EMBEDDER).orElseThrow()) {
        assertThat(restored.size()).isEqualTo(31);
        for (int i = 0; i < 30; i++) {
          assertThat(restored.contains(SCOPE, "row-" + i)).isTrue();
          assertThat(cold.documentStore().get("row-" + i)).contains("concurrent " + i);
        }
        closeStores(cold);
      }
    } finally {
      floor.abandon();
    }
  }

  @ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({
    "false,false",
    "true,false",
    "false,true",
    "true,true"
  })
  void reopeningAfterFailedUploadResumesTheLocalCheckpoint(boolean incremental, boolean grouped)
      throws Exception {
    var backend = new GatedBackend();
    var first = builder(backend, "writer", incremental).groupVectorCommits(grouped).open();
    var index = (VectorCollectionIndex) first.vectorIndex(EMBEDDER).orElseThrow();
    try {
      write(first, index, "base", "base");
      first.commit();
      backend.failUpload = true;
      write(first, index, "tail", "local checkpoint survives");
      index.checkpointForFloor();
      assertThat(backend.failed.await(10, TimeUnit.SECONDS)).isTrue();
    } finally {
      first.abandon();
    }
    var refused = builder(backend, "writer", incremental).groupVectorCommits(grouped).open();
    try {
      assertThatThrownBy(() -> refused.vectorIndex(EMBEDDER))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("cannot resume the local vector checkpoint upload");
    } finally {
      refused.abandon();
    }
    backend.failUpload = false;
    var reopened = builder(backend, "writer", incremental).groupVectorCommits(grouped).open();
    try {
      var replayed = reopened.vectorIndex(EMBEDDER).orElseThrow();
      assertThat(replayed.contains(SCOPE, "tail")).isTrue();
      try (var executor = Executors.newSingleThreadExecutor()) {
        var pending = executor.submit(reopened::commit);
        try {
          pending.get(5, TimeUnit.SECONDS);
        } finally {
          pending.cancel(true);
        }
      }
      try (var cold = builder(backend, "cold", incremental).open();
          var restored = cold.vectorIndex(EMBEDDER).orElseThrow()) {
        assertThat(restored.contains(SCOPE, "tail")).isTrue();
        closeStores(cold);
      }
    } finally {
      reopened.abandon();
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void closingUngroupedIndexCannotHideItsFailedUpload(boolean incremental) throws Exception {
    var backend = new GatedBackend();
    var floor = builder(backend, "closed-ungrouped", incremental).groupVectorCommits(false).open();
    try {
      var index = (VectorCollectionIndex) floor.vectorIndex(EMBEDDER).orElseThrow();
      write(floor, index, "base", "committed base");
      floor.commit();
      byte[] committed = backend.get(PREFIX + "MANIFEST");
      backend.failUpload = true;
      write(floor, index, "tail", "failed upload before index close");
      assertThat(backend.failed.await(10, TimeUnit.SECONDS)).isTrue();
      index.close();
      try (var executor = Executors.newSingleThreadExecutor()) {
        var committing = executor.submit(floor::commit);
        try {
          assertThatThrownBy(() -> committing.get(5, TimeUnit.SECONDS))
              .isInstanceOf(java.util.concurrent.ExecutionException.class)
              .hasCauseInstanceOf(IllegalStateException.class);
        } finally {
          committing.cancel(true);
        }
      }
      assertThat(backend.get(PREFIX + "MANIFEST")).isEqualTo(committed);
    } finally {
      floor.abandon();
    }
  }

  @ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({
    "false,false",
    "true,false",
    "false,true",
    "true,true"
  })
  void unrelatedCurrentCannotConfirmAnUnfinishedLocalCheckpoint(
      boolean incremental, boolean grouped) throws Exception {
    var backend = new GatedBackend();
    var original = builder(backend, "unconfirmed", incremental).groupVectorCommits(grouped).open();
    long restoredGeneration;
    long unfinishedGeneration;
    byte[] committedFloor;
    try {
      var index = (VectorCollectionIndex) original.vectorIndex(EMBEDDER).orElseThrow();
      write(original, index, "base", "committed base");
      original.commit();
      restoredGeneration = index.storedGeneration();
      committedFloor = backend.get(PREFIX + "MANIFEST");
      backend.failUpload = true;
      write(original, index, "tail", "unconfirmed local checkpoint");
      index.checkpointForFloor();
      unfinishedGeneration = index.storedGeneration();
      assertThat(backend.failed.await(10, TimeUnit.SECONDS)).isTrue();
    } finally {
      original.abandon();
    }
    backend.failUpload = false;
    try (var unrelated =
        VectorCollectionIndex.persistentIn(
            backend,
            PREFIX + "vectors/",
            directory.resolve("unrelated"),
            3,
            restoredGeneration,
            incremental)) {
      unrelated.upsert(
          MemoryRecord.create(
              "orphan", SCOPE, MemoryType.SEMANTIC, "unrelated upload", Map.of(), Instant.EPOCH),
          new float[] {1, 0, 0});
      unrelated.commit();
    }
    assertThat(GenerationSync.currentGeneration(backend, PREFIX + "vectors/"))
        .isGreaterThan(unfinishedGeneration);
    var refused = builder(backend, "unconfirmed", incremental).groupVectorCommits(grouped).open();
    try {
      assertThatThrownBy(() -> refused.vectorIndex(EMBEDDER))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("cannot resume the local vector checkpoint upload");
      assertThat(backend.get(PREFIX + "MANIFEST")).isEqualTo(committedFloor);
    } finally {
      refused.abandon();
    }
    try (var cold = builder(backend, "unconfirmed-cold", incremental).open();
        var index = cold.vectorIndex(EMBEDDER).orElseThrow()) {
      assertThat(index.contains(SCOPE, "base")).isTrue();
      assertThat(index.contains(SCOPE, "tail")).isFalse();
      assertThat(index.contains(SCOPE, "orphan")).isFalse();
      closeStores(cold);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void disablingGroupingAfterCrashReplaysTheDurableLocalTail(boolean incremental) throws Exception {
    var backend = new HeapStorageBackend();
    var first = builder(backend, "writer", incremental).open();
    var index = (VectorCollectionIndex) first.vectorIndex(EMBEDDER).orElseThrow();
    try {
      write(first, index, "base", "base");
      first.commit();
      write(first, index, "tail", "WAL survives a crash");
      var source = directory.resolve("writer");
      var target = directory.resolve("crashed");
      // A stable, locally durable filesystem image before close has folded the WAL.
      try (var paths = Files.walk(source)) {
        for (var path : paths.toList()) {
          var copy = target.resolve(source.relativize(path));
          if (Files.isDirectory(path)) Files.createDirectories(copy);
          else Files.copy(path, copy);
        }
      }
    } finally {
      first.abandon();
    }
    try (var reopened = builder(backend, "crashed", incremental).groupVectorCommits(false).open();
        var restored = reopened.vectorIndex(EMBEDDER).orElseThrow()) {
      assertThat(reopened.documentStore().get("tail")).contains("WAL survives a crash");
      assertThat(restored.contains(SCOPE, "tail")).isTrue();
      closeStores(reopened);
    }
  }

  private static void write(
      ObjectStoreFloor floor, VectorCollectionIndex index, String id, String text) {
    floor.documentStore().put(id, text);
    index.upsert(
        MemoryRecord.create(id, SCOPE, MemoryType.SEMANTIC, text, Map.of(), Instant.EPOCH),
        new float[] {1, 0, 0});
    index.commit();
  }

  private static void closeStores(ObjectStoreFloor floor) {
    floor.documentStore().close();
    floor.sessionStore().close();
    floor.attachmentStore().close();
    floor.erasureLedger().close();
  }
}
