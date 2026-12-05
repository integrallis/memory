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
import com.integrallis.vectors.core.SimilarityFunction;
import com.integrallis.vectors.db.VectorCollection;
import com.integrallis.vectors.db.storage.GenerationDirectory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * #317: the erasure compaction of a persistent vector index. After {@link
 * VectorCollectionIndex#compact()} returns, no generation directory on disk holds a deleted
 * document, the predecessor vectors retains for its walk-back included: the index never deletes a
 * directory itself, it pushes the dirty generations out of the retention window and waits for
 * vectors' own pruner. When the pruner does not run, it fails rather than return over dirty
 * generations, so the erasure stays pending.
 */
class ErasureCompactionTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");

  private static MemoryRecord record(String id, String content) {
    return MemoryRecord.create(id, SCOPE, MemoryType.SEMANTIC, content, Map.of(), T0);
  }

  /** The generation directories holding {@code needle}, by name. */
  private static java.util.List<String> generationsHolding(Path root, String needle)
      throws Exception {
    // vectors' pruner deletes retired generations on its own thread: a walk that meets a vanished
    // file starts again, up to ten times.
    for (var attempt = 1; ; attempt++) {
      try {
        return generationsHoldingOnce(root, needle);
      } catch (java.nio.file.NoSuchFileException | java.io.UncheckedIOException vanished) {
        if (attempt == 10) {
          throw vanished;
        }
      }
    }
  }

  private static java.util.List<String> generationsHoldingOnce(Path root, String needle)
      throws Exception {
    var holding = new ArrayList<String>();
    try (var gens = Files.list(root)) {
      for (var gen : gens.filter(Files::isDirectory).sorted().toList()) {
        var bytes = new StringBuilder();
        try (var files = Files.walk(gen)) {
          for (var file : files.filter(Files::isRegularFile).toList()) {
            bytes.append(new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1));
          }
        }
        if (bytes.indexOf(needle) >= 0) {
          holding.add(gen.getFileName().toString());
        }
      }
    }
    return holding;
  }

  @Test
  void noGenerationOnDiskHoldsADeletedDocumentAfterCompaction(@TempDir Path dir) throws Exception {
    var root = dir.resolve("vectors");
    try (var index = VectorCollectionIndex.persistentIn(root, 3)) {
      index.upsert(record("erased", "Quillfeather7Z9"), new float[] {1, 0, 0});
      index.upsert(record("kept", "Brightwater22"), new float[] {0, 1, 0});
      index.commit();
      index.upsert(record("other", "Copperfield55"), new float[] {0, 0, 1});
      index.commit();
      index.delete(SCOPE, "erased");
      index.commit();
      assertThat(generationsHolding(root, "erased")).isNotEmpty();
      var compacted = new java.util.concurrent.atomic.AtomicLong(-1);
      index.compactionHooks(() -> compacted.set(readCurrent(root)));

      index.compact();

      assertThat(generationsHolding(root, "erased"))
          .as("no generation directory, retained predecessor included, holds the deleted document")
          .isEmpty();
      assertThat(generationsHolding(root, "kept")).isNotEmpty();
      // Exactly the two generations the extra commits wrote after the compacted one.
      assertThat(GenerationDirectory.listGenerationDirectories(root))
          .containsExactlyInAnyOrder(compacted.get() + 1, compacted.get() + 2);
    }
    try (var reopened = VectorCollectionIndex.persistentIn(root, 3)) {
      assertThat(
              reopened.search(new float[] {0, 1, 0}, 5, MemoryFilter.any()).stream()
                  .map(ScoredId::id))
          .contains("kept", "other")
          .doesNotContain("erased");
    }
  }

  /**
   * #481: the compaction returns only once the retention bound holds, however the pruner's ticks
   * fall between its commits.
   *
   * <p>The wait used to end as soon as every generation older than the compacted one was gone. A
   * pruner tick between the extra commits deletes exactly those, with the compacted generation
   * still inside the window of that moment, so the wait ended at once and the compacted generation
   * stayed on disk beside its two successors: three directories where the bound is two. Under load
   * that tick lands there by chance (seen once in #477's verification); here it is put there on
   * purpose, by holding the extra commit until the pruner has run after the first of them, polling
   * the directories rather than sleeping blind.
   */
  @Test
  void theRetentionBoundHoldsWhenThePrunerTicksBetweenTheExtraCommits(@TempDir Path dir)
      throws Exception {
    var root = dir.resolve("vectors");
    try (var index = VectorCollectionIndex.persistentIn(root, 3)) {
      // A generation per commit, so the hook's commit below is the first extra generation (#339).
      index.foldMinimumBytes(0);
      index.upsert(record("erased", "Quillfeather7Z9"), new float[] {1, 0, 0});
      index.upsert(record("kept", "Brightwater22"), new float[] {0, 1, 0});
      index.commit();
      index.upsert(record("other", "Copperfield55"), new float[] {0, 0, 1});
      index.commit();
      index.delete(SCOPE, "erased");
      index.commit();
      var compacted = new java.util.concurrent.atomic.AtomicLong(-1);
      index.compactionHooks(
          () -> {
            try {
              compacted.set(GenerationDirectory.readCurrent(root));
              // The first extra commit: the placeholder's generation, one past the compacted one.
              index.commit();
              var deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
              while (oldest(root) < compacted.get()) {
                if (System.nanoTime() > deadline) {
                  throw new IllegalStateException("the pruner never ran");
                }
                Thread.sleep(20);
              }
            } catch (Exception e) {
              throw new IllegalStateException(e);
            }
          });

      index.compact();

      assertThat(GenerationDirectory.listGenerationDirectories(root))
          .as("generation directories when compact() returns")
          .containsExactlyInAnyOrder(compacted.get() + 1, compacted.get() + 2);
      assertThat(generationsHolding(root, "erased")).isEmpty();
    }
  }

  private static long readCurrent(Path root) {
    try {
      return GenerationDirectory.readCurrent(root);
    } catch (java.io.IOException e) {
      throw new java.io.UncheckedIOException(e);
    }
  }

  /**
   * #329: with a retention of R, the compaction leaves exactly the R newest generations, every one
   * of them written after the compacted one, for every R, odd or even (review of #525).
   */
  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(ints = {1, 2, 3, 4, 5, 16})
  void theCompactionKeepsExactlyTheConfiguredRetention(int retain, @TempDir Path dir)
      throws Exception {
    var root = dir.resolve("vectors");
    try (var index = VectorCollectionIndex.persistentIn(root, 3, retain)) {
      index.upsert(record("erased", "Quillfeather7Z9"), new float[] {1, 0, 0});
      index.upsert(record("kept", "Brightwater22"), new float[] {0, 1, 0});
      index.commit();
      for (var i = 0; i < 4; i++) {
        index.upsert(record("other-" + i, "Copperfield55"), new float[] {0, 0, 1});
        index.commit();
      }
      index.delete(SCOPE, "erased");
      index.commit();
      var compacted = new java.util.concurrent.atomic.AtomicLong(-1);
      index.compactionHooks(() -> compacted.set(readCurrent(root)));

      index.compact();

      var on = GenerationDirectory.listGenerationDirectories(root);
      var current = readCurrent(root);
      assertThat(on)
          .as("retain %d", retain)
          .containsExactlyInAnyOrderElementsOf(
              java.util.stream.LongStream.rangeClosed(current - retain + 1, current)
                  .boxed()
                  .toList());
      assertThat(on.stream().mapToLong(Long::longValue).min().orElseThrow())
          .as("retain %d: the oldest generation left is written after the compacted one", retain)
          .isGreaterThan(compacted.get());
      assertThat(generationsHolding(root, "erased")).isEmpty();
      assertThat(index.diagnostics())
          .containsEntry("retainGenerations", String.valueOf(retain))
          .containsEntry("generationsOnDisk", String.valueOf(retain));
    }
  }

  @Test
  void aRetentionAboveSixteenIsRefused(@TempDir Path dir) {
    assertThatThrownBy(() -> VectorCollectionIndex.persistentIn(dir.resolve("vectors"), 3, 17))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("at most 16");
  }

  /**
   * The extra commits run under the pass's deadline (review of #525): a pass out of time stops
   * pushing, leaves no placeholder, and fails, so the erasure stays pending instead of writing
   * generations without end.
   */
  @Test
  void theExtraCommitsStopAtTheDeadline(@TempDir Path dir) throws Exception {
    var root = dir.resolve("vectors");
    try (var index = VectorCollectionIndex.persistentIn(root, 3, 16)) {
      index.upsert(record("erased", "Quillfeather7Z9"), new float[] {1, 0, 0});
      index.upsert(record("kept", "Brightwater22"), new float[] {0, 1, 0});
      index.commit();
      index.delete(SCOPE, "erased");
      index.commit();
      index.pruneWait(Duration.ZERO);
      var size = index.size();
      var before = readCurrent(root);

      assertThatThrownBy(index::compact).isInstanceOf(IllegalStateException.class);

      // The fold of the write log and the compaction itself, and none of the sixteen extra commits
      // a retention of 16 asks for.
      assertThat(readCurrent(root) - before)
          .as("generations written by a pass out of time")
          .isLessThanOrEqualTo(2);
      assertThat(index.size()).isEqualTo(size);
    }
  }

  /**
   * The retention lag is logged, not failed (#481 follow-up): with every generation older than the
   * compacted one gone the erasure is complete, so a compacted generation the pruner cannot delete
   * yet leaves the pass successful, on disk beside its successors.
   */
  @Test
  void aRetentionLagAfterTheErasureIsLoggedNotFailed(@TempDir Path dir) throws Exception {
    var root = dir.resolve("vectors");
    var compacted = new java.util.concurrent.atomic.AtomicLong(-1);
    java.io.File locked = null;
    try (var index = VectorCollectionIndex.persistentIn(root, 3)) {
      index.upsert(record("erased", "Quillfeather7Z9"), new float[] {1, 0, 0});
      index.upsert(record("kept", "Brightwater22"), new float[] {0, 1, 0});
      index.commit();
      index.delete(SCOPE, "erased");
      index.commit();
      index.pruneWait(Duration.ofSeconds(3));
      var lockedRef = new java.util.concurrent.atomic.AtomicReference<java.io.File>();
      index.compactionHooks(
          () -> {
            compacted.set(readCurrent(root));
            // The pruner can delete everything but the compacted generation's files.
            var directory =
                root.resolve(
                        com.integrallis.vectors.db.storage.FileFormat.generationDirName(
                            compacted.get()))
                    .toFile();
            assertThat(directory.setWritable(false)).isTrue();
            lockedRef.set(directory);
          });
      try {
        index.compact();
      } finally {
        locked = lockedRef.get();
        if (locked != null) {
          locked.setWritable(true);
        }
      }
      assertThat(generationsHolding(root, "erased")).isEmpty();
      assertThat(GenerationDirectory.listGenerationDirectories(root))
          .as("the compacted generation, still on disk when the pass returned")
          .contains(compacted.get());
    }
  }

  private static long oldest(Path root) throws java.io.IOException {
    return GenerationDirectory.listGenerationDirectories(root).stream()
        .mapToLong(Long::longValue)
        .min()
        .orElse(Long.MAX_VALUE);
  }

  /**
   * The discard staging area is erasure surface (#317, #339): generations a crash left in {@code
   * <root>-damage/discarding/} hold record text, so the compaction deletes them before it returns
   * and no byte of the erased text is left anywhere beside the collection.
   */
  @Test
  void theCompactionDeletesWhatACrashLeftInTheDiscardStagingArea(@TempDir Path dir)
      throws Exception {
    var root = dir.resolve("vectors");
    var staged = dir.resolve("vectors-damage").resolve("discarding").resolve("gen-7");
    try (var index = VectorCollectionIndex.persistentIn(root, 3)) {
      index.upsert(record("kept", "Brightwater22"), new float[] {0, 1, 0});
      index.commit();
      // As a crash mid-discard leaves it, while this index is open.
      Files.createDirectories(staged);
      Files.writeString(staged.resolve("metadata.bin"), "Quillfeather7Z9");

      index.compact();

      assertThat(dir.resolve("vectors-damage").resolve("discarding")).doesNotExist();
      try (var files = Files.walk(dir)) {
        for (var file : files.filter(Files::isRegularFile).toList()) {
          assertThat(new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1))
              .as("%s", file)
              .doesNotContain("Quillfeather7Z9");
        }
      }
    }
  }

  /**
   * An erasure and a forget that land inside the compaction, between the collection's compaction
   * and the extra commit that pushes the old generations out, are not undone: the compaction never
   * writes a record's document again, so the erased document stays deleted (not resurrected, its
   * text in no generation once a later compaction runs) and the forgotten one stays closed.
   */
  @Test
  void anErasureAndAForgetInsideTheCompactionAreNotUndone(@TempDir Path dir) throws Exception {
    var root = dir.resolve("vectors");
    var erased = record("erased-mid-pass", "Quillfeather7Z9");
    var forgotten = record("forgotten-mid-pass", "Zanzibarite88");
    try (var index = VectorCollectionIndex.persistentIn(root, 3)) {
      index.upsert(erased, new float[] {1, 0, 0});
      index.upsert(forgotten, new float[] {0.9f, 0.1f, 0});
      index.upsert(record("kept", "Brightwater22"), new float[] {0, 1, 0});
      index.commit();
      index.compactionHooks(
          () -> {
            index.delete(SCOPE, "erased-mid-pass");
            index.upsertRecord(forgotten.invalidate(T0.plusSeconds(10)));
            index.commit();
          });

      index.compact();

      assertThat(index.contains(SCOPE, "erased-mid-pass")).as("resurrected").isFalse();
      var validNow =
          index.search(new float[] {1, 0, 0}, 5, MemoryFilter.any().validAt(T0.plusSeconds(20)));
      assertThat(validNow.stream().map(ScoredId::id)).doesNotContain("forgotten-mid-pass");
      index.compactionHooks(() -> {});
      index.compact();
      assertThat(generationsHolding(root, "erased-mid-pass")).isEmpty();
    }
    try (var reopened = VectorCollectionIndex.persistentIn(root, 3)) {
      assertThat(reopened.contains(SCOPE, "erased-mid-pass")).isFalse();
      assertThat(
              reopened
                  .search(new float[] {1, 0, 0}, 5, MemoryFilter.any().validAt(T0.plusSeconds(20)))
                  .stream()
                  .map(ScoredId::id))
          .doesNotContain("forgotten-mid-pass");
    }
  }

  private static final String PLACEHOLDER = "memory.erasure-purge.placeholder";

  /**
   * The placeholder is never a memory: not counted by {@code size()} while live, deleted on open
   * when a pass failed between its two commits, and refused as a memory id.
   */
  @Test
  void thePlaceholderIsNeverCountedSurvivesNoReopenAndIsRefusedAsAnId(@TempDir Path dir) {
    var root = dir.resolve("vectors");
    try (var index = VectorCollectionIndex.persistentIn(root, 3)) {
      index.upsert(record("kept", "Brightwater22"), new float[] {0, 1, 0});
      index.commit();
      index.compactionHooks(
          () -> {
            index.commit();
            assertThat(index.size()).as("counted while live").isEqualTo(1);
            throw new IllegalStateException("crash after the placeholder's commit");
          });
      assertThatThrownBy(index::compact).hasMessageContaining("crash after");
      assertThat(index.size()).isEqualTo(1);
    }
    try (var reopened = VectorCollectionIndex.persistentIn(root, 3)) {
      assertThat(reopened.size()).isEqualTo(1);
      assertThat(reopened.holdsDocument(PLACEHOLDER)).as("deleted on open").isFalse();
      assertThatThrownBy(
              () -> reopened.upsert(record(PLACEHOLDER, "a memory"), new float[] {1, 0, 0}))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("reserved");
      assertThatThrownBy(() -> reopened.upsertRecord(record(PLACEHOLDER, "a memory")))
          .isInstanceOf(IllegalArgumentException.class);
    }
  }

  @Test
  void anEmptiedCollectionIsCompactedCleanAndHoldsNoPlaceholder(@TempDir Path dir)
      throws Exception {
    var root = dir.resolve("vectors");
    try (var index = VectorCollectionIndex.persistentIn(root, 3)) {
      index.upsert(record("erased", "Quillfeather7Z9"), new float[] {1, 0, 0});
      index.commit();
      index.delete(SCOPE, "erased");
      index.commit();

      index.compact();

      assertThat(generationsHolding(root, "erased")).isEmpty();
      assertThat(index.size()).isZero();
    }
  }

  @Test
  void withoutVectorsPrunerTheCompactionFailsRatherThanReturnOverDirtyGenerations(
      @TempDir Path dir) {
    var root = dir.resolve("vectors");
    var collection =
        VectorCollection.builder()
            .dimension(3)
            .metric(SimilarityFunction.COSINE)
            .storagePath(root)
            .build();
    try (var index = VectorCollectionIndex.over(collection, 3)) {
      // Long enough for the two extra commits, which now run under the same deadline (review of
      // #525), on a loaded machine; the pruner never runs here, so the wait for it then times out.
      index.pruneWait(Duration.ofSeconds(5));
      index.upsert(record("erased", "Quillfeather7Z9"), new float[] {1, 0, 0});
      index.upsert(record("kept", "Brightwater22"), new float[] {0, 1, 0});
      index.commit();
      index.delete(SCOPE, "erased");
      index.commit();

      assertThatThrownBy(index::compact).hasMessageContaining("pruner did not delete");
    }
  }
}
