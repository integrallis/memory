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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The embedding job's pure parts: the byte-identity comparison a box's vectors are checked with,
 * the key export, and the manifest rows the box refuses or accepts. The {@code embed} command needs
 * the real model and the dataset files, and is exercised by the pilot's committed timing.
 */
class EmbedJobTest {

  private static final String MODEL = "test-embedder";
  private static final int DIMENSION = 4;

  @TempDir Path directory;

  /** Deterministic vectors from the text, with a per-instance offset so two caches can differ. */
  private record OffsetEmbedder(float offset) implements Embedder {
    @Override
    public float[] embed(String text) {
      var vector = new float[DIMENSION];
      vector[0] = text.length() + offset;
      vector[1] = 1.0f;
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
    return java.util.stream.IntStream.range(0, count).mapToObj(i -> "text " + i).toList();
  }

  private Path cacheFile(String model) throws IOException {
    var cache = EmbeddingCache.open(model, DIMENSION);
    return cache.file();
  }

  @Test
  void identicalCachesCompareAsByteIdentical() throws IOException {
    EmbeddingCache.open(MODEL, DIMENSION).embedAll(texts(6), new OffsetEmbedder(0f));
    var records = EmbeddingCache.readRecords(cacheFile(MODEL));

    var comparison = EmbedJob.compare(records, records);

    assertThat(comparison.left()).isEqualTo(6);
    assertThat(comparison.right()).isEqualTo(6);
    assertThat(comparison.shared()).isEqualTo(6);
    assertThat(comparison.identical()).isEqualTo(6);
    assertThat(comparison.differing()).isZero();
    assertThat(comparison.describe()).contains("6 byte-identical, 0 differ");
  }

  @Test
  void aDifferingVectorIsCountedWithItsDistanceNotHidden() throws IOException {
    EmbeddingCache.open(MODEL, DIMENSION).embedAll(texts(6), new OffsetEmbedder(0f));
    var left = EmbeddingCache.readRecords(cacheFile(MODEL));
    // The same six texts under a second model name, one of them perturbed in one lane.
    EmbeddingCache.open("other", DIMENSION).embedAll(texts(6), new OffsetEmbedder(0f));
    var right = new java.util.HashMap<>(EmbeddingCache.readRecords(cacheFile("other")));
    var digest = EmbeddingCache.digest("text 3");
    var perturbed = right.get(digest).clone();
    perturbed[0] += 0.5f;
    right.put(digest, perturbed);

    var comparison = EmbedJob.compare(left, right);

    assertThat(comparison.shared()).isEqualTo(6);
    assertThat(comparison.identical()).isEqualTo(5);
    assertThat(comparison.differing()).isEqualTo(1);
    assertThat(comparison.maxAbsDiff()).isEqualTo(0.5, org.assertj.core.data.Offset.offset(1e-6));
    assertThat(comparison.minCosine()).isLessThan(1.0).isGreaterThan(0.9);
  }

  @Test
  void cachesWithNoSharedDigestsShareNothing() throws IOException {
    EmbeddingCache.open(MODEL, DIMENSION).embedAll(texts(3), new OffsetEmbedder(0f));
    var left = EmbeddingCache.readRecords(cacheFile(MODEL));
    EmbeddingCache.open("other", DIMENSION)
        .embedAll(List.of("unrelated a", "unrelated b"), new OffsetEmbedder(0f));
    var right = EmbeddingCache.readRecords(cacheFile("other"));

    var comparison = EmbedJob.compare(left, right);

    assertThat(comparison.shared()).isZero();
    assertThat(comparison.identical()).isZero();
    assertThat(comparison.left()).isEqualTo(3);
    assertThat(comparison.right()).isEqualTo(2);
  }

  @Test
  void keysExportsEveryDigestUnderAHeader() throws IOException {
    EmbeddingCache.open(MODEL, DIMENSION).embedAll(texts(5), new OffsetEmbedder(0f));
    var out = directory.resolve("keys.tsv");

    var written = EmbedJob.keys(cacheFile(MODEL), out);

    var lines = Files.readAllLines(out, StandardCharsets.UTF_8);
    assertThat(written).isEqualTo(5);
    assertThat(lines).hasSize(6);
    assertThat(lines.getFirst()).isEqualTo("digest");
    assertThat(lines.subList(1, 6))
        .containsExactlyInAnyOrderElementsOf(
            texts(5).stream().map(EmbeddingCache::digest).toList());
  }

  @Test
  void manifestRowsSkipTheHeaderAndBlankLinesAndKeepEmptyTrailingColumns() throws IOException {
    var manifest = directory.resolve("manifest.tsv");
    Files.writeString(
        manifest,
        "digest\tjobs\tchars\tlocator\n"
            + "d1\t289\t12\tlme-s@125:q1\n"
            + "\n"
            + "d2\t289,c5\t7\t\n",
        StandardCharsets.UTF_8);

    var rows = EmbedJob.rows(manifest);

    assertThat(rows).hasSize(2);
    assertThat(rows.get(0)).containsExactly("d1", "289", "12", "lme-s@125:q1");
    assertThat(rows.get(1)).containsExactly("d2", "289,c5", "7", "");
  }

  @Test
  void aDigestIsStableAcrossCachesSoManifestsTravelWithoutText() {
    Map<String, String> byDigest = Map.of(EmbeddingCache.digest("the same text"), "the same text");
    assertThat(byDigest).containsKey(EmbeddingCache.digest("the same text"));
    assertThat(EmbeddingCache.digest("a")).isNotEqualTo(EmbeddingCache.digest("b"));
  }
}
