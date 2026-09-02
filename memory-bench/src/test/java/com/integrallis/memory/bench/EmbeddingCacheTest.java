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
package com.integrallis.memory.bench;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.inference.Embedder;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The cache exists so that hours of embedding survive a failure. These tests are about that
 * promise: that work is on disk before the run ends, that a run killed mid-write loses one batch
 * rather than everything, and that a resumed run does not pay for what it already has.
 */
class EmbeddingCacheTest {

  private static final String MODEL = "test-model";
  private static final int DIMENSION = 4;

  @TempDir Path directory;

  /** Counts how many texts the model was actually asked to encode. */
  private static final class CountingEmbedder implements Embedder {
    private final List<String> seen = new ArrayList<>();

    @Override
    public float[] embed(String text) {
      seen.add(text);
      var vector = new float[DIMENSION];
      vector[0] = text.length();
      return vector;
    }

    @Override
    public int dimension() {
      return DIMENSION;
    }
  }

  @BeforeEach
  void pointCacheAtTempDirectory() {
    System.setProperty("memory.bench.embeddingCache", directory.toString());
    System.setProperty("memory.bench.embedBatch", "4");
  }

  private static List<String> texts(int count) {
    return IntStream.range(0, count).mapToObj(i -> "memory number " + i).toList();
  }

  private Path cacheFile() throws IOException {
    try (var files = Files.list(directory)) {
      return files.filter(p -> p.toString().endsWith(".vec")).findFirst().orElseThrow();
    }
  }

  @Test
  void workIsOnDiskBeforeTheRunFinishes() throws IOException {
    // The whole point: a batch that completed is durable, not held until the end.
    var cache = EmbeddingCache.open(MODEL, DIMENSION);
    cache.embedAll(texts(12), new CountingEmbedder());

    assertThat(Files.size(cacheFile())).isPositive();
    assertThat(EmbeddingCache.open(MODEL, DIMENSION).loadedCount()).isEqualTo(12);
  }

  @Test
  void aResumedRunDoesNotPayForWhatItAlreadyHas() {
    EmbeddingCache.open(MODEL, DIMENSION).embedAll(texts(12), new CountingEmbedder());

    var second = new CountingEmbedder();
    var vectors = EmbeddingCache.open(MODEL, DIMENSION).embedAll(texts(12), second);

    assertThat(second.seen).isEmpty();
    assertThat(vectors).hasSize(12).allSatisfy(v -> assertThat(v).hasSize(DIMENSION));
  }

  @Test
  void aRunKilledMidWriteLosesOneRecordRatherThanAllOfThem() throws IOException {
    EmbeddingCache.open(MODEL, DIMENSION).embedAll(texts(12), new CountingEmbedder());
    var file = cacheFile();
    var whole = Files.readAllBytes(file);

    // Cut three bytes off the last record: what a process killed mid-append leaves behind.
    Files.write(file, java.util.Arrays.copyOf(whole, whole.length - 3));

    var recovered = EmbeddingCache.open(MODEL, DIMENSION);
    assertThat(recovered.loadedCount()).isEqualTo(11);
    // And the partial tail is gone, so the file is clean to append to again.
    assertThat(Files.size(file)).isLessThan(whole.length);

    var embedder = new CountingEmbedder();
    recovered.embedAll(texts(12), embedder);
    assertThat(embedder.seen).containsExactly("memory number 11");
    assertThat(EmbeddingCache.open(MODEL, DIMENSION).loadedCount()).isEqualTo(12);
  }

  @Test
  void aCacheTruncatedToNothingStillWorks() throws IOException {
    EmbeddingCache.open(MODEL, DIMENSION).embedAll(texts(4), new CountingEmbedder());
    Files.write(cacheFile(), new byte[] {1, 2});

    var recovered = EmbeddingCache.open(MODEL, DIMENSION);
    assertThat(recovered.loadedCount()).isZero();

    var embedder = new CountingEmbedder();
    recovered.embedAll(texts(4), embedder);
    assertThat(embedder.seen).hasSize(4);
  }

  @Test
  void identicalTextsAreEncodedOnce() {
    var embedder = new CountingEmbedder();
    var repeated = List.of("same", "other", "same", "same");

    var vectors = EmbeddingCache.open(MODEL, DIMENSION).embedAll(repeated, embedder);

    assertThat(embedder.seen).containsExactlyInAnyOrder("same", "other");
    assertThat(vectors).hasSize(4);
    assertThat(vectors.get(0)).isEqualTo(vectors.get(2));
  }
}
