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
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The persistent rung: memories survive the process, in vectors' memory-mapped storage.
 *
 * <p>The mandate's order is embedded → VM-bound → <b>persistent, MMAP-style like vectors</b> →
 * distribution. This is the third, and it is the one that has to be demonstrated rather than
 * configured: {@code storagePath} is one builder call, and a builder call that quietly did nothing
 * would leave a store that looks persistent, reports persistent, and loses everything on restart.
 * Memory has been bitten by exactly that shape of defect before — a property set, an effect absent.
 *
 * <p>Note what is <em>not</em> asserted here: that anything is literally {@code mmap}'d. That is
 * the library's implementation choice and could change without breaking any promise made to memory.
 * What is asserted is the promise itself — writes committed before a close are readable, filterable
 * and correctly scored after a reopen, with nothing re-embedded.
 */
class PersistentVectorIndexTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");

  private static MemoryRecord record(String id, String content, Map<String, String> metadata) {
    return MemoryRecord.create(id, SCOPE, MemoryType.SEMANTIC, content, metadata, T0);
  }

  private static List<String> ids(List<ScoredId> hits) {
    return hits.stream().map(ScoredId::id).toList();
  }

  @Test
  @DisplayName("memories committed before a close are still searchable after a reopen")
  void survivesRestart(@TempDir Path dir) {
    var root = dir.resolve("segments");
    try (var index = VectorCollectionIndex.persistentIn(root, 3)) {
      index.upsert(record("a", "jordan lives in berlin", Map.of()), new float[] {1, 0, 0});
      index.upsert(record("b", "jordan works at acme", Map.of()), new float[] {0, 1, 0});
      index.commit();
    }

    try (var reopened = VectorCollectionIndex.persistentIn(root, 3)) {
      // Nothing was re-embedded and no reindex ran: the vectors are on disk, which is the whole
      // difference between this and FileDocumentStore, whose log memory has to replay and re-embed.
      assertThat(ids(reopened.search(new float[] {1, 0, 0}, 10, MemoryFilter.any()))).contains("a");
      assertThat(reopened.search(new float[] {0, 1, 0}, 1, MemoryFilter.any()).getFirst().id())
          .isEqualTo("b");
    }
  }

  @Test
  @DisplayName("the filter attributes survive too, not just the vectors")
  void filterAttributesSurviveRestart(@TempDir Path dir) {
    var root = dir.resolve("segments");
    var invalidated =
        record("gone", "jordan lived in lisbon", Map.of()).invalidate(T0.plusSeconds(1));
    try (var index = VectorCollectionIndex.persistentIn(root, 3)) {
      index.upsert(
          record("live", "jordan lives in berlin", Map.of("topic", "city")), new float[] {1, 0, 0});
      index.upsert(invalidated, new float[] {1, 0, 0});
      index.commit();
    }

    try (var reopened = VectorCollectionIndex.persistentIn(root, 3)) {
      // A persisted vector with no persisted validity would answer point-in-time queries wrongly
      // while looking entirely healthy -- the failure mode this test exists for.
      var later = MemoryFilter.any().validAt(T0.plusSeconds(60));
      assertThat(ids(reopened.search(new float[] {1, 0, 0}, 10, later))).containsExactly("live");

      var earlier = MemoryFilter.any().validAt(T0);
      assertThat(ids(reopened.search(new float[] {1, 0, 0}, 10, earlier)))
          .containsExactlyInAnyOrder("live", "gone");

      assertThat(
              ids(
                  reopened.search(
                      new float[] {1, 0, 0}, 10, MemoryFilter.any().withMetadata("topic", "city"))))
          .containsExactly("live");
    }
  }

  @Test
  @DisplayName("uncommitted writes are not promised, and losing them is not a corrupt store")
  void uncommittedWritesAreNotPromised(@TempDir Path dir) {
    var root = dir.resolve("segments");
    try (var index = VectorCollectionIndex.persistentIn(root, 3)) {
      index.upsert(record("committed", "kept", Map.of()), new float[] {1, 0, 0});
      index.commit();
      // Staged and never published. The SPI says writes are staged until commit, so this is the
      // documented boundary rather than data loss -- and a reopen must still be sane either way.
      index.upsert(record("staged", "maybe", Map.of()), new float[] {0, 1, 0});
    }

    try (var reopened = VectorCollectionIndex.persistentIn(root, 3)) {
      assertThat(ids(reopened.search(new float[] {1, 0, 0}, 10, MemoryFilter.any())))
          .contains("committed");
    }
  }

  @Test
  @DisplayName("the storage root is created and actually written to")
  void writesLandOnDisk(@TempDir Path dir) throws Exception {
    var root = dir.resolve("nested").resolve("segments");
    try (var index = VectorCollectionIndex.persistentIn(root, 3)) {
      index.upsert(record("a", "jordan lives in berlin", Map.of()), new float[] {1, 0, 0});
      index.commit();
    }

    // Asserting bytes exist, because "persistent" that leaves an empty directory is the exact
    // declaration-without-effect this project keeps paying for.
    assertThat(Files.isDirectory(root)).isTrue();
    try (var entries = Files.walk(root)) {
      assertThat(entries.filter(Files::isRegularFile).findAny())
          .withFailMessage("storage root has no files; nothing was actually persisted")
          .isPresent();
    }
  }

  @Test
  @DisplayName("record text is not stored in the vector collection (#330)")
  void textIsNotStoredOnDisk(@TempDir Path dir) throws Exception {
    var root = dir.resolve("segments");
    var sensitive = "vault code Ravenmoor11";
    try (var index = VectorCollectionIndex.persistentIn(root, 3)) {
      index.upsert(record("a", sensitive, Map.of()), new float[] {1, 0, 0});
      index.commit();
    }

    try (var entries = Files.walk(root)) {
      for (var file : entries.filter(Files::isRegularFile).toList()) {
        var bytes = Files.readAllBytes(file);
        var asString = new String(bytes, java.nio.charset.StandardCharsets.ISO_8859_1);
        assertThat(asString)
            .as("no file in the vector collection should contain record text")
            .doesNotContain(sensitive);
      }
    }

    // Search still works because vectors and metadata are intact.
    try (var reopened = VectorCollectionIndex.persistentIn(root, 3)) {
      assertThat(ids(reopened.search(new float[] {1, 0, 0}, 10, MemoryFilter.any()))).contains("a");
    }
  }

  @Test
  @DisplayName("memories committed to an object-store backend are still searchable after a reopen")
  void survivesRestartOverObjectStore(@TempDir Path dir) throws Exception {
    var cache = dir.resolve("cache");
    Files.createDirectories(cache);
    var backend = new com.integrallis.vectors.storage.backend.LocalFileStorageBackend(dir);
    try (var index =
        VectorCollectionIndex.persistentIn(
            backend, "test-scope", cache, 3, VectorCollectionIndex.CURRENT)) {
      index.upsert(record("a", "jordan lives in berlin", Map.of()), new float[] {1, 0, 0});
      index.upsert(record("b", "jordan works at acme", Map.of()), new float[] {0, 1, 0});
      index.commit();
    }

    try (var reopened =
        VectorCollectionIndex.persistentIn(
            backend, "test-scope", cache, 3, VectorCollectionIndex.CURRENT)) {
      assertThat(ids(reopened.search(new float[] {1, 0, 0}, 10, MemoryFilter.any())))
          .contains("a", "b");
    }
  }
}
