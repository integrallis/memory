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
import com.integrallis.vectors.db.storage.FileFormat;
import com.integrallis.vectors.db.storage.GenerationDirectory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * #317: the vector index's erasure compaction deletes the generations a pruned collection no longer
 * needs, and nothing a concurrent commit is publishing. A commit renames its new generation
 * directory into place before it rewrites {@code CURRENT}, so a generation newer than the {@code
 * CURRENT} the compaction read must survive; and a commit that completes between that read and the
 * prune keeps its generation and its document.
 */
class VectorCompactionConcurrencyTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");

  private static MemoryRecord record(String id, String content) {
    return MemoryRecord.create(id, SCOPE, MemoryType.SEMANTIC, content, Map.of(), T0);
  }

  private static String bytesUnder(Path root) throws Exception {
    var all = new StringBuilder();
    try (var paths = Files.walk(root)) {
      for (var path : paths.filter(Files::isRegularFile).toList()) {
        all.append(new String(Files.readAllBytes(path), StandardCharsets.ISO_8859_1));
      }
    }
    return all.toString();
  }

  @Test
  void aGenerationNewerThanCurrentSurvivesThePrune(@TempDir Path dir) throws Exception {
    var root = dir.resolve("vectors");
    try (var index = VectorCollectionIndex.persistentIn(root, 3)) {
      index.upsert(record("erased", "Quillfeather7Z9"), new float[] {1, 0, 0});
      index.upsert(record("kept", "Brightwater22"), new float[] {0, 1, 0});
      index.commit();
      index.delete("erased");
      index.commit();
      var publishing = new Path[1];
      // As a concurrent commit leaves the root between its rename and its CURRENT rewrite: a
      // complete-looking generation directory one past CURRENT.
      index.beforePrune(
          () -> {
            try {
              var current = GenerationDirectory.readCurrent(root);
              publishing[0] = root.resolve(FileFormat.generationDirName(current + 1));
              Files.createDirectories(publishing[0]);
              Files.writeString(publishing[0].resolve("being-published"), "x");
            } catch (Exception e) {
              throw new AssertionError(e);
            }
          });

      index.compact();

      assertThat(publishing[0]).exists();
      assertThat(bytesUnder(root)).doesNotContain("Quillfeather7Z9");
      Files.delete(publishing[0].resolve("being-published"));
      Files.delete(publishing[0]);
    }
  }

  @Test
  void aCommitBetweenReadingCurrentAndPruningKeepsItsGenerationAndItsDocument(@TempDir Path dir)
      throws Exception {
    var root = dir.resolve("vectors");
    var writer = Executors.newSingleThreadExecutor();
    try {
      try (var index = VectorCollectionIndex.persistentIn(root, 3)) {
        index.upsert(record("erased", "Quillfeather7Z9"), new float[] {1, 0, 0});
        index.upsert(record("kept", "Brightwater22"), new float[] {0, 1, 0});
        index.commit();
        index.delete("erased");
        index.commit();
        index.beforePrune(
            () -> {
              try {
                writer
                    .submit(
                        () -> {
                          index.upsert(record("late", "Copperfield55"), new float[] {0, 0, 1});
                          index.commit();
                        })
                    .get(10, TimeUnit.SECONDS);
              } catch (Exception e) {
                throw new AssertionError("a commit during the prune did not complete", e);
              }
            });

        index.compact();

        assertThat(bytesUnder(root)).doesNotContain("Quillfeather7Z9");
      }
      try (var reopened = VectorCollectionIndex.persistentIn(root, 3)) {
        assertThat(
                reopened.search(new float[] {0, 0, 1}, 3, MemoryFilter.any()).stream()
                    .map(ScoredId::id))
            .contains("late", "kept")
            .doesNotContain("erased");
      }
    } finally {
      writer.shutdownNow();
    }
  }
}
