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

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.query.ScoredId;
import com.integrallis.vectors.core.Document;
import com.integrallis.vectors.core.SimilarityFunction;
import com.integrallis.vectors.db.VectorCollection;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * #330: a collection written before the index stopped storing record text (#379) stays readable,
 * and its text leaves the collection. A document that carries text is reported as needing a
 * refresh, so the store's reindex rewrites it without the text, keeping its vector; the commit that
 * publishes the rewrite compacts, so the old generations that held the text leave disk.
 */
class LegacyTextTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final String TEXT = "the vault code is Ravenmoor11";

  @Test
  void aDocumentCarryingTextIsReadableAndRewrittenWithoutIt(@TempDir Path dir) throws Exception {
    var root = dir.resolve("vectors");
    var record = MemoryRecord.create("a", SCOPE, MemoryType.SEMANTIC, TEXT, Map.of(), T0);
    // As a build before #379 wrote it: the record's text stored beside its vector, in the current
    // id and attribute encoding, so nothing but the text marks it as old.
    try (var old =
        VectorCollection.builder()
            .dimension(3)
            .metric(SimilarityFunction.COSINE)
            .storagePath(root)
            .build()) {
      old.upsert(
          new Document(
              VectorCollectionIndex.documentId(SCOPE.segmentKey(), "a"),
              new float[] {1, 0, 0},
              TEXT,
              MemoryFilters.metadataOf(record)));
      old.commit();
    }
    assertThat(filesHolding(root)).isTrue();

    try (var index = VectorCollectionIndex.persistentIn(root, 3)) {
      assertThat(index.search(new float[] {1, 0, 0}, 1, MemoryFilter.any()))
          .extracting(ScoredId::id)
          .containsExactly("a");
      assertThat(index.needsReembedding(record)).isFalse();
      assertThat(index.needsRefresh(record)).as("a document that carries text").isTrue();

      assertThat(index.upsertRecord(record)).isTrue();
      index.commit();
      assertThat(index.needsRefresh(record)).isFalse();

      // No separate compaction: the commit that rewrote a document carrying text compacts, so the
      // text leaves every generation, the retained predecessor included.
      assertThat(filesHolding(root)).as("the text anywhere under the collection").isFalse();
      assertThat(index.vectorOf(SCOPE, "a"))
          .hasValueSatisfying(v -> assertThat(v[0]).isEqualTo(1f));
    }
  }

  /** A collection as a build before #379 wrote it: {@code n} documents carrying their text. */
  private static void legacy(Path root, int n) {
    try (var old =
        VectorCollection.builder()
            .dimension(3)
            .metric(SimilarityFunction.COSINE)
            .storagePath(root)
            .build()) {
      for (var i = 0; i < n; i++) {
        var record = legacyRecord(i);
        old.upsert(
            new Document(
                VectorCollectionIndex.documentId(SCOPE.segmentKey(), record.id()),
                new float[] {1, i, 0},
                record.content(),
                MemoryFilters.metadataOf(record)));
      }
      old.commit();
    }
  }

  private static MemoryRecord legacyRecord(int i) {
    return MemoryRecord.create("a" + i, SCOPE, MemoryType.SEMANTIC, TEXT + " " + i, Map.of(), T0);
  }

  private static long generation(Path root) throws Exception {
    return com.integrallis.vectors.db.storage.GenerationDirectory.readCurrent(root);
  }

  @Test
  void aCompactionThatFailsAfterItsWorkIsNotRepeatedAtEveryCommit(@TempDir Path dir)
      throws Exception {
    var root = dir.resolve("vectors");
    legacy(root, 5);
    try (var index = VectorCollectionIndex.persistentIn(root, 3)) {
      // The compaction does its work, then its wait for the pruner fails at once.
      index.pruneWait(java.time.Duration.ZERO);
      for (var i = 0; i < 5; i++) {
        index.upsertRecord(legacyRecord(i));
      }
      index.commit();
      for (var c = 0; c < 3; c++) {
        index.upsert(
            MemoryRecord.create("w" + c, SCOPE, MemoryType.SEMANTIC, "x", Map.of(), T0),
            new float[] {0, 0, 1});
        var before = generation(root);
        index.commit();
        assertThat(generation(root))
            .as("plain commit %d after the failed compaction: logged, no generation written", c)
            .isEqualTo(before);
      }
    }
  }

  @Test
  void aCompactionThatFailedBeforeARestartRunsAtTheFirstCommitAfterIt(@TempDir Path dir)
      throws Exception {
    var root = dir.resolve("vectors");
    legacy(root, 5);
    // A discard staging area that cannot be deleted refuses the compaction before it starts.
    var staging = root.resolveSibling("vectors-damage").resolve("discarding");
    var stuck = staging.resolve("sub");
    try (var index = VectorCollectionIndex.persistentIn(root, 3)) {
      Files.createDirectories(stuck);
      Files.writeString(stuck.resolve("f"), "x");
      assertThat(stuck.toFile().setWritable(false)).isTrue();
      for (var i = 0; i < 5; i++) {
        index.upsertRecord(legacyRecord(i));
      }
      index.commit();
      assertThat(filesHolding(root)).as("the text, while the compaction cannot run").isTrue();
    } finally {
      stuck.toFile().setWritable(true);
    }
    try (var index = VectorCollectionIndex.persistentIn(root, 3)) {
      index.upsert(
          MemoryRecord.create("w", SCOPE, MemoryType.SEMANTIC, "x", Map.of(), T0),
          new float[] {0, 0, 1});
      index.commit();
      assertThat(filesHolding(root))
          .as("the text after the first commit following the restart")
          .isFalse();
    }
  }

  @Test
  void aMarkerThatCannotBeWrittenLeavesTheWriteUnappliedAndIsWrittenNextTime(@TempDir Path dir)
      throws Exception {
    var root = dir.resolve("vectors");
    legacy(root, 5);
    var marker = root.resolve(VectorCollectionIndex.LEGACY_TEXT_MARKER);
    try (var index = VectorCollectionIndex.persistentIn(root, 3)) {
      var before = index.search(new float[] {1, 3, 0}, 5, MemoryFilter.any());
      assertThat(root.toFile().setWritable(false)).isTrue();
      try {
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> index.delete(SCOPE, "a3"))
            .isInstanceOf(java.io.UncheckedIOException.class);
        assertThat(index.contains(SCOPE, "a3")).as("the refused delete").isTrue();
        assertThat(index.search(new float[] {1, 3, 0}, 5, MemoryFilter.any()))
            .as("search, as before the refused delete")
            .isEqualTo(before);
      } finally {
        root.toFile().setWritable(true);
      }
      // The flag was never set without its marker: the next change that drops text writes it.
      index.upsertRecord(legacyRecord(4));
      assertThat(Files.exists(marker)).as("the marker, once the root is writable").isTrue();
    }
  }

  @Test
  void aLegacyRewriteStagedDuringACompactionKeepsItsMarker(@TempDir Path dir) throws Exception {
    var root = dir.resolve("vectors");
    legacy(root, 5);
    var marker = root.resolve(VectorCollectionIndex.LEGACY_TEXT_MARKER);
    try (var index = VectorCollectionIndex.persistentIn(root, 3)) {
      index.upsertRecord(legacyRecord(0));
      assertThat(Files.exists(marker)).isTrue();
      // Another writer's legacy rewrite lands after the collection was compacted and before the
      // pass finishes: that compaction did not cover it.
      var once = new java.util.concurrent.atomic.AtomicBoolean();
      index.compactionHooks(
          () -> {
            if (once.compareAndSet(false, true)) {
              index.upsertRecord(legacyRecord(1));
            }
          });
      index.commit(); // compacts for record 0
      assertThat(Files.exists(marker))
          .as("the marker of the rewrite the compaction did not cover")
          .isTrue();
      index.compactionHooks(() -> {});
      index.upsert(
          MemoryRecord.create("w", SCOPE, MemoryType.SEMANTIC, "x", Map.of(), T0),
          new float[] {0, 0, 1});
      index.commit();
      assertThat(Files.exists(marker)).isFalse();
      for (var i = 2; i < 5; i++) {
        index.upsertRecord(legacyRecord(i));
      }
      index.commit();
      assertThat(filesHolding(root)).isFalse();
    }
  }

  private static boolean filesHolding(Path root) throws Exception {
    try (var walk = Files.walk(root)) {
      for (var file : walk.filter(Files::isRegularFile).toList()) {
        if (new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1).contains(TEXT)) {
          return true;
        }
      }
    }
    return false;
  }
}
