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

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.vectors.db.GenerationSync;
import com.integrallis.vectors.storage.backend.HeapStorageBackend;
import com.integrallis.vectors.storage.backend.StorageBackend;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Structural observations only: generation publications and bytes sent, never storage latency. */
@EnabledIfSystemProperty(named = "checkpoint.measure", matches = "true")
class FloorCheckpointMeasurementTest {
  private static final int DIM = 256;
  private static final int BATCH = 32;
  private static final String PREFIX = "checkpoint/";
  private static final MemoryScope SCOPE = MemoryScope.of("qualification", "owner");
  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          throw new AssertionError("precomputed vectors only");
        }

        @Override
        public int dimension() {
          return DIM;
        }
      };
  @TempDir Path directory;

  @ParameterizedTest
  @CsvSource({"1024,false", "1024,true", "4096,false", "4096,true"})
  void measure(int n, boolean incremental) throws Exception {
    boolean grouped = Boolean.getBoolean("checkpoint.grouped");
    for (String operation : List.of("append", "replace", "delete")) {
      var backend = new CountingBackend();
      var local = directory.resolve(operation);
      var expected = new LinkedHashMap<String, float[]>();
      try (var floor = builder(backend, local, incremental, grouped).open();
          var index = (VectorCollectionIndex) floor.vectorIndex(EMBEDDER).orElseThrow()) {
        for (int i = 0; i < n; i++) write(floor, index, expected, i, 0);
        index.commit();
        awaitShipped(backend, index);
        floor.commit();
        backend.bytes.set(0);
        backend.puts.set(0);
        long previous = index.storedGeneration();
        long generations = 0;
        long logicalPayload = 0;
        for (int i = 0; i < BATCH; i++) {
          if (operation.equals("delete")) {
            String id = "record-" + i;
            floor.documentStore().delete(id);
            index.delete(SCOPE, id);
            expected.remove(id);
          } else {
            write(floor, index, expected, operation.equals("append") ? n + i : i, 1);
          }
          index.commit();
          if (index.storedGeneration() != previous) {
            generations++;
            logicalPayload += payload(local, index.storedGeneration());
            previous = index.storedGeneration();
          }
        }
        awaitShipped(backend, index);
        floor.commit();
        awaitShipped(backend, index);
        // Baseline shipping is asynchronous; pin the completed vector snapshot as well.
        floor.commit();
        if (index.storedGeneration() != previous) {
          generations++;
          logicalPayload += payload(local, index.storedGeneration());
        }
        assertThat(index.size()).isEqualTo(expected.size());
        var ranking = index.search(vector(n + 7, 3), 10, MemoryFilter.any().inScope(SCOPE));
        try (var restored =
                builder(backend, directory.resolve(operation + "-cold"), incremental, grouped)
                    .open();
            var cold = (VectorCollectionIndex) restored.vectorIndex(EMBEDDER).orElseThrow()) {
          assertThat(cold.size()).isEqualTo(expected.size());
          for (var entry : expected.entrySet()) {
            assertThat(cold.vectorOf(SCOPE, entry.getKey()))
                .hasValueSatisfying(v -> assertThat(v).containsExactly(entry.getValue()));
            int row = Integer.parseInt(entry.getKey().substring("record-".length()));
            int revision = (operation.equals("replace") && row < BATCH) || row >= n ? 1 : 0;
            assertThat(restored.documentStore().get(entry.getKey()))
                .contains("Checkpoint structural record " + row + " revision " + revision);
          }
          if (operation.equals("delete")) {
            for (int i = 0; i < BATCH; i++) {
              assertThat(restored.documentStore().get("record-" + i)).isEmpty();
              assertThat(cold.contains(SCOPE, "record-" + i)).isFalse();
            }
          }
          assertThat(cold.search(vector(n + 7, 3), 10, MemoryFilter.any().inScope(SCOPE)))
              .extracting(com.integrallis.memory.api.query.ScoredId::id)
              .containsExactlyElementsOf(
                  ranking.stream().map(com.integrallis.memory.api.query.ScoredId::id).toList());
          closeStores(restored);
        }
        System.out.printf(
            java.util.Locale.ROOT,
            "FLOOR_CHECKPOINT {\"n\":%d,\"incremental\":%s,\"grouped\":%s,\"operation\":\"%s\",\"writes\":%d,\"generations\":%d,\"generationPayloadLengths\":%d,\"putBytes\":%d,\"puts\":%d,\"storedRecords\":%d}%n",
            n,
            incremental,
            grouped,
            operation,
            BATCH,
            generations,
            logicalPayload,
            backend.bytes.get(),
            backend.puts.get(),
            expected.size());
        closeStores(floor);
      }
    }
  }

  private static ObjectStoreFloor.Builder builder(
      StorageBackend backend, Path local, boolean incremental, boolean grouped) throws Exception {
    var builder =
        ObjectStoreFloor.builder(backend, PREFIX, local)
            .commitInterval(Duration.ZERO)
            .incrementalVectors(incremental)
            .retryWithBackoff(false);
    if (grouped) {
      // The frozen baseline instrument compiles before this candidate API exists.
      ObjectStoreFloor.Builder.class
          .getMethod("groupVectorCommits", boolean.class)
          .invoke(builder, true);
    }
    return builder;
  }

  private static void write(
      ObjectStoreFloor floor,
      VectorCollectionIndex index,
      Map<String, float[]> expected,
      int i,
      int revision) {
    String id = "record-" + i;
    String text = "Checkpoint structural record " + i + " revision " + revision;
    float[] vector = vector(i, revision);
    floor.documentStore().put(id, text);
    index.upsert(
        MemoryRecord.create(id, SCOPE, MemoryType.SEMANTIC, text, Map.of(), Instant.EPOCH), vector);
    // Expected unit vectors under the SPI contract.
    double norm = 0;
    for (float v : vector) norm += (double) v * v;
    float[] normalized = vector.clone();
    double magnitude = Math.sqrt(norm);
    for (int j = 0; j < normalized.length; j++) normalized[j] = (float) (normalized[j] / magnitude);
    expected.put(id, normalized);
  }

  private static float[] vector(int i, int revision) {
    var random = new Random(33925000L + 31L * i + revision);
    float[] v = new float[DIM];
    for (int j = 0; j < DIM; j++) v[j] = random.nextFloat() - 0.5f;
    return v;
  }

  private static long payload(Path local, long generation) throws IOException {
    try (var files =
        Files.walk(
            local
                .resolve("vectors")
                .resolve(
                    com.integrallis.vectors.db.storage.FileFormat.generationDirName(generation)))) {
      long bytes = 0;
      for (Path file : files.filter(Files::isRegularFile).toList()) bytes += Files.size(file);
      return bytes;
    }
  }

  private static void awaitShipped(StorageBackend backend, VectorCollectionIndex index)
      throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
    while (GenerationSync.currentGeneration(backend, PREFIX + "vectors/")
        < index.storedGeneration()) {
      if (System.nanoTime() >= deadline) throw new AssertionError("vector shipping timed out");
      Thread.sleep(10);
    }
  }

  private static void closeStores(ObjectStoreFloor floor) {
    floor.documentStore().close();
    floor.sessionStore().close();
    floor.attachmentStore().close();
    floor.erasureLedger().close();
  }

  private static final class CountingBackend implements StorageBackend {
    private final StorageBackend delegate = new HeapStorageBackend();
    final AtomicLong bytes = new AtomicLong();
    final AtomicLong puts = new AtomicLong();

    @Override
    public synchronized void put(String key, byte[] value) throws IOException {
      delegate.put(key, value);
      bytes.addAndGet(value.length);
      puts.incrementAndGet();
    }

    @Override
    public synchronized byte[] get(String key) throws IOException {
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
    public ConditionalPutResult conditionalPut(String key, byte[] value, String expectedEtag)
        throws IOException {
      var result = delegate.conditionalPut(key, value, expectedEtag);
      bytes.addAndGet(value.length);
      puts.incrementAndGet();
      return result;
    }
  }
}
