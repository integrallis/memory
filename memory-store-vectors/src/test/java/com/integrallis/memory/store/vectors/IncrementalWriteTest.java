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

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.query.ScoredId;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * #339: a write costs bytes in proportion to the record, not to the collection.
 *
 * <p>Every commit with staged work wrote a whole new generation of the collection (vectors' {@code
 * FLAT} commit rewrites {@code vectors.bin}, {@code metadata.bin} and {@code idmap.bin} in full),
 * so one remembered memory cost a copy of every memory already stored: 2.4 to 3.9 MB per write at
 * 10^3 records and 23 to 30 MB at about 10^4 (E129). Bytes written are deterministic, so they are
 * counted here directly: the size of every file an operation created plus the growth of every file
 * it appended to.
 */
class IncrementalWriteTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final String LOG = "memory-writes.log";

  private static MemoryRecord record(String id) {
    return MemoryRecord.create(id, SCOPE, MemoryType.SEMANTIC, "memory " + id, Map.of(), T0);
  }

  private static float[] vector(Random random, int dimension) {
    var v = new float[dimension];
    for (var i = 0; i < dimension; i++) {
      v[i] = (float) random.nextGaussian();
    }
    return v;
  }

  /** Every regular file under {@code root}, by path, with its size. */
  private static Map<Path, Long> sizes(Path root) {
    for (var attempt = 1; ; attempt++) {
      var out = new HashMap<Path, Long>();
      try (var walk = Files.walk(root)) {
        for (var file : walk.filter(Files::isRegularFile).toList()) {
          out.put(file, Files.size(file));
        }
        return out;
      } catch (IOException | UncheckedIOException vanished) {
        // vectors' pruner deletes retired generations on its own thread
        if (attempt == 10) {
          throw new IllegalStateException(vanished);
        }
      }
    }
  }

  /** Bytes the step between {@code before} and {@code after} wrote: new files and growth. */
  private static long written(Map<Path, Long> before, Map<Path, Long> after) {
    var bytes = 0L;
    for (var entry : after.entrySet()) {
      var previous = before.get(entry.getKey());
      if (previous == null) {
        bytes += entry.getValue();
      } else if (entry.getValue() > previous) {
        bytes += entry.getValue() - previous;
      }
    }
    return bytes;
  }

  private static long generationBytes(Path root) {
    try {
      var current = com.integrallis.vectors.db.storage.GenerationDirectory.readCurrent(root);
      var dir =
          root.resolve(com.integrallis.vectors.db.storage.FileFormat.generationDirName(current));
      return sizes(dir).values().stream().mapToLong(Long::longValue).sum();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  @Test
  @DisplayName("a committed write costs a few records' bytes, however large the collection")
  void aWriteCostsBytesInProportionToTheRecord(@TempDir Path dir) {
    var root = dir.resolve("vectors");
    var dimension = 64;
    var seeded = 2_500;
    var writes = 2_500;
    var random = new Random(7);
    try (var index = VectorCollectionIndex.persistentIn(root, dimension)) {
      for (var i = 0; i < seeded; i++) {
        index.upsert(record("seed-" + i), vector(random, dimension));
      }
      index.commit();
      // What one record costs in a generation: the yardstick the bound is stated in.
      var recordBytes = (double) generationBytes(root) / seeded;

      var total = 0L;
      var largest = 0L;
      for (var i = 0; i < writes; i++) {
        var before = sizes(root);
        index.upsert(record("write-" + i), vector(random, dimension));
        index.commit();
        var bytes = written(before, sizes(root));
        total += bytes;
        largest = Math.max(largest, bytes);
        // Amortised over every write so far, at every point: a write appends its record to the
        // write log, and the log is folded into a generation only once it reaches a quarter of
        // the generation, so the folds cost at most four records per write on top.
        assertThat((double) total / (i + 1))
            .as(
                "mean bytes per write after %d writes into %d records (one record is %.0f bytes"
                    + " in a generation; main wrote the whole collection every time)",
                i + 1, seeded + i, recordBytes)
            .isLessThanOrEqualTo(8 * recordBytes);
      }
      System.out.printf(
          "[#339] %d writes into %d records: %d bytes written, mean %.0f per write, largest %d;"
              + " one record %.0f bytes in a generation%n",
          writes, seeded, total, (double) total / writes, largest, recordBytes);
      assertThat(index.size()).isEqualTo(seeded + writes);
      // The folds still happen: the log does not grow without bound.
      assertThat(largest)
          .as("a write that folded the log")
          .isGreaterThan((long) (100 * recordBytes));
    }
  }

  @Test
  @DisplayName("committed writes survive a close and reopen, and search exactly as before")
  void committedWritesSurviveReopenAndRankAlike(@TempDir Path dir) {
    var root = dir.resolve("vectors");
    var dimension = 16;
    var random = new Random(11);
    var query = vector(random, dimension);
    List<ScoredId> before;
    try (var index = VectorCollectionIndex.persistentIn(root, dimension)) {
      for (var i = 0; i < 40; i++) {
        index.upsert(record("m" + i), vector(random, dimension));
        index.commit();
      }
      index.upsertRecord(record("m3").invalidate(T0.plusSeconds(5)));
      index.delete(SCOPE, "m7");
      index.commit();
      before = index.search(query, 10, MemoryFilter.any().validAt(T0.plusSeconds(60)));
      assertThat(index.size()).isEqualTo(39);
    }
    try (var reopened = VectorCollectionIndex.persistentIn(root, dimension)) {
      assertThat(reopened.size()).isEqualTo(39);
      assertThat(reopened.contains(SCOPE, "m7")).isFalse();
      assertThat(reopened.contains(SCOPE, "m39")).isTrue();
      assertThat(reopened.search(query, 10, MemoryFilter.any().validAt(T0.plusSeconds(60))))
          .isEqualTo(before)
          .extracting(ScoredId::id)
          .doesNotContain("m3", "m7");
    }
  }

  @Test
  @DisplayName("a torn last frame of the write log is dropped; everything before it replays")
  void aTornTailIsDropped(@TempDir Path dir) throws IOException {
    var root = dir.resolve("vectors");
    try (var index = VectorCollectionIndex.persistentIn(root, 3)) {
      index.upsert(record("a"), new float[] {1, 0, 0});
      index.commit();
      index.upsert(record("b"), new float[] {0, 1, 0});
      index.commit();
    }
    var log = root.resolve(LOG);
    // A crash mid-append: the frame's length promises bytes that never arrived.
    Files.write(log, new byte[] {0, 0, 1, 0, 9, 9}, StandardOpenOption.APPEND);
    var tornLength = Files.size(log);

    try (var reopened = VectorCollectionIndex.persistentIn(root, 3)) {
      assertThat(reopened.size()).isEqualTo(2);
      assertThat(Files.size(log))
          .as("a reader leaves the file as it found it")
          .isEqualTo(tornLength);
      reopened.upsert(record("c"), new float[] {0, 0, 1});
      reopened.commit();
    }
    try (var again = VectorCollectionIndex.persistentIn(root, 3)) {
      assertThat(again.size()).isEqualTo(3);
      assertThat(again.search(new float[] {0, 0, 1}, 1, MemoryFilter.any()))
          .extracting(ScoredId::id)
          .containsExactly("c");
    }
  }

  @Test
  @DisplayName("a damaged frame with frames after it is refused, deleting nothing")
  void aDamagedFrameInsideTheLogIsRefused(@TempDir Path dir) throws IOException {
    var root = dir.resolve("vectors");
    try (var index = VectorCollectionIndex.persistentIn(root, 3)) {
      index.upsert(record("a"), new float[] {1, 0, 0});
      index.commit();
      index.upsert(record("b"), new float[] {0, 1, 0});
      index.commit();
      index.upsert(record("c"), new float[] {0, 0, 1});
      index.commit();
    }
    var log = root.resolve(LOG);
    var bytes = Files.readAllBytes(log);
    // Inside the first frame's payload, not its length: the frame fails its checksum and is
    // followed by a whole frame, which a torn append cannot leave behind.
    bytes[24] ^= 0x5A;
    Files.write(log, bytes);

    assertThatThrownBy(() -> VectorCollectionIndex.persistentIn(root, 3))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("Nothing was deleted");
    assertThat(Files.readAllBytes(log)).isEqualTo(bytes);
  }

  @Test
  @DisplayName("the erasure compaction leaves no byte of a deleted record in any file of the root")
  void compactionLeavesNoDeletedRecordInAnyFile(@TempDir Path dir) throws IOException {
    var root = dir.resolve("vectors");
    try (var index = VectorCollectionIndex.persistentIn(root, 3)) {
      index.upsert(record("erased-Quillfeather7Z9"), new float[] {1, 0, 0});
      index.upsert(record("kept-Brightwater22"), new float[] {0, 1, 0});
      index.commit();
      index.delete(SCOPE, "erased-Quillfeather7Z9");
      index.commit();
      assertThat(filesHolding(root, "Quillfeather7Z9")).isNotEmpty();

      index.compact();

      assertThat(filesHolding(root, "Quillfeather7Z9")).isEmpty();
      assertThat(filesHolding(root, "Brightwater22")).isNotEmpty();
    }
    try (var reopened = VectorCollectionIndex.persistentIn(root, 3)) {
      assertThat(reopened.contains(SCOPE, "kept-Brightwater22")).isTrue();
      assertThat(reopened.contains(SCOPE, "erased-Quillfeather7Z9")).isFalse();
    }
  }

  private static List<Path> filesHolding(Path root, String needle) throws IOException {
    for (var attempt = 1; ; attempt++) {
      try (var walk = Files.walk(root)) {
        var out = new java.util.ArrayList<Path>();
        for (var file : walk.filter(Files::isRegularFile).toList()) {
          if (new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1).contains(needle)) {
            out.add(file);
          }
        }
        return out;
      } catch (java.nio.file.NoSuchFileException | UncheckedIOException vanished) {
        if (attempt == 10) {
          throw vanished;
        }
      }
    }
  }
}
