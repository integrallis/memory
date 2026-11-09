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
import com.integrallis.vectors.core.SimilarityFunction;
import com.integrallis.vectors.db.VectorCollection;
import com.integrallis.vectors.db.storage.FileFormat;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * #339 and #329: what the persistent collection leaves on disk.
 *
 * <p>Every commit with staged work writes a whole new generation directory. Before this, nothing
 * ever deleted one, so a long-lived store kept every generation it had written (304 directories,
 * 1.47 GB, at 10^3 records in the #325 pilot). The collection now runs vectors' own pruner, which
 * keeps the current generation and {@code RETAINED_GENERATIONS - 1} predecessors and never deletes
 * one a reader still holds.
 */
class GenerationRetentionTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");

  /** Long enough for several pruner ticks on a loaded CI machine. */
  private static final long WAIT_MILLIS = 20 * VectorCollectionIndex.PRUNE_INTERVAL.toMillis();

  private static MemoryRecord record(String id) {
    return MemoryRecord.create(id, SCOPE, MemoryType.SEMANTIC, "memory " + id, Map.of(), T0);
  }

  private static long generations(Path root) {
    try (var entries = Files.list(root)) {
      return entries
          .filter(Files::isDirectory)
          .filter(p -> p.getFileName().toString().startsWith(FileFormat.GENERATION_DIR_PREFIX))
          .count();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** Polls until the directory holds at most {@code bound} generations, or the wait runs out. */
  private static long awaitAtMost(Path root, long bound) throws InterruptedException {
    var deadline = System.currentTimeMillis() + WAIT_MILLIS;
    var count = generations(root);
    while (count > bound && System.currentTimeMillis() < deadline) {
      Thread.sleep(50);
      count = generations(root);
    }
    return count;
  }

  @Test
  @DisplayName("generations written by many commits are reclaimed down to the retention bound")
  void manyCommitsStayBounded(@TempDir Path dir) throws InterruptedException {
    var root = dir.resolve("vectors");
    try (var index = VectorCollectionIndex.persistentIn(root, 2)) {
      for (var i = 0; i < 12; i++) {
        index.upsert(record("m" + i), new float[] {1, i});
        index.commit();
      }
      assertThat(awaitAtMost(root, VectorCollectionIndex.RETAINED_GENERATIONS))
          .isLessThanOrEqualTo(VectorCollectionIndex.RETAINED_GENERATIONS);
      assertThat(index.size()).isEqualTo(12);
    }
    try (var reopened = VectorCollectionIndex.persistentIn(root, 2)) {
      assertThat(reopened.size()).isEqualTo(12);
      assertThat(reopened.search(new float[] {1, 0}, 1, MemoryFilter.any()))
          .extracting(ScoredId::id)
          .containsExactly("m0");
    }
  }

  @Test
  @DisplayName("generations left by a store that never pruned are reclaimed when it is reopened")
  void leftoversAreReclaimedOnReopen(@TempDir Path dir) throws InterruptedException {
    var root = dir.resolve("vectors");
    // What main left behind: a collection opened without the pruner, one generation per commit.
    try (var unpruned =
        VectorCollectionIndex.over(
            VectorCollection.builder()
                .dimension(2)
                .metric(SimilarityFunction.COSINE)
                .storagePath(root)
                .build(),
            2)) {
      for (var i = 0; i < 8; i++) {
        unpruned.upsert(record("m" + i), new float[] {1, i});
        unpruned.commit();
      }
    }
    assertThat(generations(root)).isGreaterThan(VectorCollectionIndex.RETAINED_GENERATIONS);

    try (var reopened = VectorCollectionIndex.persistentIn(root, 2)) {
      assertThat(awaitAtMost(root, VectorCollectionIndex.RETAINED_GENERATIONS))
          .isLessThanOrEqualTo(VectorCollectionIndex.RETAINED_GENERATIONS);
      assertThat(reopened.size()).isEqualTo(8);
    }
  }

  @Test
  @DisplayName("an access-time touch changes nothing the collection stores")
  void touchChangesNoIndexedAttribute() {
    // MemoryStore no longer re-publishes a record to the vector index when only its access
    // bookkeeping changed (#339). That is correct only while the collection stores neither field;
    // this fails the moment metadataOf starts writing one, so the store's shortcut cannot silently
    // leave stale attributes behind.
    var original = record("a");
    var touched = original.withAccess(T0.plusSeconds(3600)).withAccess(T0.plusSeconds(7200));
    assertThat(touched.accessCount()).isEqualTo(original.accessCount() + 2);
    assertThat(MemoryFilters.metadataOf(touched)).isEqualTo(MemoryFilters.metadataOf(original));
    assertThat(touched.content()).isEqualTo(original.content());
    assertThat(touched.id()).isEqualTo(original.id());
  }
}
