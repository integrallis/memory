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
import com.integrallis.vectors.db.storage.Checksums;
import com.integrallis.vectors.db.storage.FileFormat;
import com.integrallis.vectors.db.storage.GenerationDirectory;
import com.integrallis.vectors.db.storage.Manifest;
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
 * ever deleted one: after 200 operations at 10^3 records a store held 202 or 203 generation
 * directories (E129). The collection now runs vectors' own pruner, which keeps the current
 * generation and {@code RETAINED_GENERATIONS - 1} predecessors and never deletes one a reader still
 * holds, prunes once more when a writer closes it, and discards generations it cannot read rather
 * than opening silently empty under them.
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

  @Test
  @DisplayName("short-lived processes that close before the first pruner tick stay bounded")
  void shortLivedOpensStayBounded(@TempDir Path dir) {
    // The daemon's first tick is PRUNE_INTERVAL after open and close() cancels it, so a CLI command
    // that opens, commits once and exits never ran it: 20 such commands left 21 directories.
    var root = dir.resolve("vectors");
    for (var run = 0; run < 20; run++) {
      try (var index = VectorCollectionIndex.persistentIn(root, 2)) {
        index.upsert(record("m" + run), new float[] {1, run});
        index.commit();
      }
    }
    // Each writer prunes as it closes, to RETAINED_GENERATIONS.
    assertThat(generations(root))
        .isLessThanOrEqualTo(VectorCollectionIndex.RETAINED_GENERATIONS + 1);
    try (var reopened = VectorCollectionIndex.persistentIn(root, 2)) {
      assertThat(reopened.size()).isEqualTo(20);
    }
  }

  /** Overwrites every generation's manifest, so none of them passes vectors' checksum. */
  private static void damageEveryGeneration(Path root) throws IOException {
    try (var entries = Files.list(root)) {
      for (var generation : entries.toList()) {
        if (generation.getFileName().toString().startsWith(FileFormat.GENERATION_DIR_PREFIX)) {
          Files.write(generation.resolve(FileFormat.MANIFEST_FILE), new byte[64]);
        }
      }
    }
  }

  @Test
  @DisplayName(
      "damaged generations: discarded with a content-free report, writes continue past them")
  void damagedGenerationsAreDiscarded(@TempDir Path dir) throws Exception {
    var root = dir.resolve("vectors");
    try (var index = VectorCollectionIndex.persistentIn(root, 2)) {
      for (var i = 0; i < 6; i++) {
        index.upsert(record("m" + i), new float[] {1, i});
        index.commit();
      }
    }
    // Closing after those writes left the retained generations only, gen-0 among the pruned: the
    // state the review reproduced.
    assertThat(generations(root)).isLessThanOrEqualTo(VectorCollectionIndex.RETAINED_GENERATIONS);
    damageEveryGeneration(root);

    try (var reopened = VectorCollectionIndex.persistentIn(root, 2)) {
      // No generation is readable, so the collection is discarded before vectors opens it (which
      // would bootstrap an empty gen-0 under the damage). That is not silent: the opening says so.
      var report = reopened.diagnostics();
      assertThat(report).containsEntry("damageRecoveries", "1");
      assertThat(report).containsEntry("generationsDiscarded", "2");
      var written = Path.of(report.get("damageReport"));
      assertThat(written).startsWith(dir.resolve("vectors-damage")).isRegularFile();
      assertThat(Files.readString(written)).contains("\"valid\": false");
      // Nothing that held record text survives anywhere under the data directory (#339 review B2:
      // an erasure would otherwise certify PURGED over it).
      assertThat(filesContaining(dir, "memory m")).isEmpty();
      assertThat(reopened.size()).isZero();
      // The repro failed at its fourth commit, colliding with a damaged directory; these go past
      // every number the damaged collection had used.
      for (var i = 0; i < 10; i++) {
        reopened.upsert(record("n" + i), new float[] {1, i});
        reopened.commit();
      }
      assertThat(reopened.size()).isEqualTo(10);
    }
    try (var again = VectorCollectionIndex.persistentIn(root, 2)) {
      assertThat(again.size()).isEqualTo(10);
      assertThat(again.diagnostics()).containsEntry("damageRecoveries", "0");
    }
  }

  @Test
  @DisplayName("a valid generation above CURRENT (crash before the pointer write) is adopted")
  void unpublishedValidGenerationIsAdopted(@TempDir Path dir) throws Exception {
    var root = dir.resolve("vectors");
    try (var index = VectorCollectionIndex.persistentIn(root, 2)) {
      for (var i = 0; i < 3; i++) {
        index.upsert(record("m" + i), new float[] {1, i});
        index.commit();
      }
    }
    var newest = GenerationDirectory.readCurrent(root);
    // vectors renames gen-N into place and only then rewrites CURRENT; a crash between the two
    // leaves CURRENT naming N-1 with both generations intact.
    GenerationDirectory.writeCurrentAtomic(root, newest - 1);

    try (var reopened = VectorCollectionIndex.persistentIn(root, 2)) {
      assertThat(reopened.diagnostics())
          .containsEntry("damageRecoveries", "0")
          .containsEntry("generationsDiscarded", "0")
          .containsEntry("unpublishedGenerationsAdopted", "1");
      assertThat(reopened.size()).isEqualTo(3);
      assertThat(GenerationDirectory.readCurrent(root)).isEqualTo(newest);
      assertThat(Files.exists(dir.resolve("vectors-damage"))).isFalse();
      // And the next commit does not collide with the generation that was unpublished.
      reopened.upsert(record("m3"), new float[] {1, 3});
      reopened.commit();
      assertThat(reopened.size()).isEqualTo(4);
    }
  }

  @Test
  @DisplayName("a discard interrupted by a crash is finished at the next open")
  void interruptedDiscardIsFinished(@TempDir Path dir) throws Exception {
    var root = dir.resolve("vectors");
    try (var index = VectorCollectionIndex.persistentIn(root, 2)) {
      index.upsert(record("m0"), new float[] {1, 0});
      index.commit();
    }
    // What a crash mid-discard leaves: a generation moved to the staging area, not yet deleted.
    var staging = dir.resolve("vectors-damage").resolve("discarding");
    Files.createDirectories(staging.resolve("gen-0000000000000007"));
    Files.writeString(staging.resolve("gen-0000000000000007").resolve("metadata.bin"), "memory m9");

    try (var reopened = VectorCollectionIndex.persistentIn(root, 2)) {
      assertThat(Files.exists(staging)).isFalse();
      assertThat(filesContaining(dir, "memory m9")).isEmpty();
      assertThat(reopened.size()).isEqualTo(1);
    }
  }

  /** Flips a byte in the middle of the generation's metadata.bin, so its CRC no longer matches. */
  private static void corruptMetadata(Path generation) throws IOException {
    var file = generation.resolve(FileFormat.METADATA_FILE);
    var bytes = Files.readAllBytes(file);
    bytes[bytes.length / 2] ^= 0x55;
    Files.write(file, bytes);
  }

  @Test
  @DisplayName("a store whose only generation, gen-0, is damaged opens after a discard")
  void damagedGenZeroOnlyOpens(@TempDir Path dir) throws Exception {
    // vectors bootstraps gen-0 at the first open; damaged, its bootstrap would collide with it
    // ("generation directory already exists") on every later open (re-review probe One.java).
    var root = dir.resolve("vectors");
    VectorCollectionIndex.persistentIn(root, 2).close();
    Files.write(
        root.resolve(FileFormat.generationDirName(0)).resolve(FileFormat.MANIFEST_FILE),
        new byte[64]);

    try (var reopened = VectorCollectionIndex.persistentIn(root, 2)) {
      assertThat(reopened.diagnostics()).containsEntry("damageRecoveries", "1");
      reopened.upsert(record("m0"), new float[] {1, 0});
      reopened.commit();
      assertThat(reopened.size()).isEqualTo(1);
    }
    try (var again = VectorCollectionIndex.persistentIn(root, 2)) {
      assertThat(again.diagnostics()).containsEntry("damageRecoveries", "0");
      assertThat(again.size()).isEqualTo(1);
    }
  }

  @Test
  @DisplayName("both generations of a one-commit store damaged, gen-0 among them: opens, twice")
  void damagedGenerationsIncludingGenZeroOpen(@TempDir Path dir) throws Exception {
    var root = dir.resolve("vectors");
    try (var index = VectorCollectionIndex.persistentIn(root, 2)) {
      index.upsert(record("m0"), new float[] {1, 0});
      index.commit();
    }
    assertThat(GenerationDirectory.listGenerationDirectories(root))
        .containsExactlyInAnyOrder(0L, 1L);
    for (var number : GenerationDirectory.listGenerationDirectories(root)) {
      corruptMetadata(root.resolve(FileFormat.generationDirName(number)));
    }

    try (var reopened = VectorCollectionIndex.persistentIn(root, 2)) {
      assertThat(reopened.diagnostics()).containsEntry("damageRecoveries", "1");
      assertThat(reopened.size()).isZero();
      assertThat(filesContaining(dir, "memory m0")).isEmpty();
    }
    try (var again = VectorCollectionIndex.persistentIn(root, 2)) {
      assertThat(again.diagnostics()).containsEntry("damageRecoveries", "0");
    }
  }

  /**
   * Makes the generation unloadable while every checksum still passes: its idmap becomes garbage
   * and its manifest records the garbage's CRC (re-review scenario E).
   */
  static void forgeUnloadable(Path generation) throws Exception {
    var idmap = generation.resolve(FileFormat.IDMAP_FILE);
    var garbage = new byte[(int) Files.size(idmap)];
    java.util.Arrays.fill(garbage, (byte) 0x7f);
    Files.write(idmap, garbage);
    var manifest = Manifest.readFrom(generation.resolve(FileFormat.MANIFEST_FILE));
    var crc = Checksums.ofFilePrefix(idmap, garbage.length).crc32();
    var components = Manifest.class.getRecordComponents();
    var values = new Object[components.length];
    var types = new Class<?>[components.length];
    for (var i = 0; i < components.length; i++) {
      types[i] = components[i].getType();
      values[i] =
          "idmapBinCrc32".equals(components[i].getName())
              ? crc
              : components[i].getAccessor().invoke(manifest);
    }
    Files.delete(generation.resolve(FileFormat.MANIFEST_FILE));
    Manifest.class
        .getDeclaredConstructor(types)
        .newInstance(values)
        .writeTo(generation.resolve(FileFormat.MANIFEST_FILE));
  }

  private static void writeThree(Path root) {
    try (var index = VectorCollectionIndex.persistentIn(root, 2)) {
      for (var i = 0; i < 3; i++) {
        index.upsert(record("m" + i), new float[] {1, i});
        index.commit();
      }
    }
  }

  @Test
  @DisplayName(
      "an unpublished generation vectors cannot load is discarded; the previous one serves")
  void unloadableUnpublishedGenerationFallsBack(@TempDir Path dir) throws Exception {
    var root = dir.resolve("vectors");
    writeThree(root);
    var newest = GenerationDirectory.readCurrent(root);
    GenerationDirectory.writeCurrentAtomic(root, newest - 1);
    forgeUnloadable(root.resolve(FileFormat.generationDirName(newest)));

    try (var reopened = VectorCollectionIndex.persistentIn(root, 2)) {
      assertThat(reopened.diagnostics())
          .containsEntry("unpublishedGenerationsAdopted", "0")
          .containsEntry("generationsDiscarded", "1");
      assertThat(reopened.size()).isEqualTo(2);
      assertThat(GenerationDirectory.readCurrent(root)).isEqualTo(newest - 1);
      assertThat(filesContaining(dir, "memory m2")).isEmpty();
      reopened.upsert(record("m2"), new float[] {1, 2});
      reopened.commit();
    }
    try (var again = VectorCollectionIndex.persistentIn(root, 2)) {
      assertThat(again.size()).isEqualTo(3);
    }
  }

  @Test
  @DisplayName("CURRENT naming a generation vectors cannot load (a crash mid-adoption) still opens")
  void unloadableCurrentGenerationFallsBack(@TempDir Path dir) throws Exception {
    // Re-review probe R3 P1: the state an adoption leaves when the process dies between its
    // pointer write and its guarded reopen. The FIRST open must apply the same fallback.
    var root = dir.resolve("vectors");
    writeThree(root);
    var newest = GenerationDirectory.readCurrent(root);
    forgeUnloadable(root.resolve(FileFormat.generationDirName(newest)));

    try (var reopened = VectorCollectionIndex.persistentIn(root, 2)) {
      assertThat(reopened.diagnostics()).containsEntry("generationsDiscarded", "1");
      assertThat(reopened.size()).isEqualTo(2);
      assertThat(GenerationDirectory.readCurrent(root)).isEqualTo(newest - 1);
    }
    try (var again = VectorCollectionIndex.persistentIn(root, 2)) {
      assertThat(again.size()).isEqualTo(2);
      assertThat(again.diagnostics()).containsEntry("damageRecoveries", "0");
    }
  }

  @Test
  @DisplayName("with no loadable generation left, the fallback discards all and opens fresh")
  void noLoadableGenerationLeftOpensFresh(@TempDir Path dir) throws Exception {
    var root = dir.resolve("vectors");
    writeThree(root);
    var retained = GenerationDirectory.listGenerationDirectories(root);
    for (var number : retained) {
      forgeUnloadable(root.resolve(FileFormat.generationDirName(number)));
    }

    try (var reopened = VectorCollectionIndex.persistentIn(root, 2)) {
      assertThat(reopened.diagnostics())
          .containsEntry("generationsDiscarded", String.valueOf(retained.size()));
      assertThat(reopened.size()).isZero();
      assertThat(filesContaining(dir, "memory m")).isEmpty();
      reopened.upsert(record("n0"), new float[] {1, 0});
      reopened.commit();
    }
    try (var again = VectorCollectionIndex.persistentIn(root, 2)) {
      assertThat(again.size()).isEqualTo(1);
    }
  }

  @Test
  @DisplayName("an unreadable payload file fails the open loudly and deletes nothing")
  void otherReadFailuresPropagate(@TempDir Path dir) throws Exception {
    // Not every failure is damage: a payload file that exists but cannot be read must propagate,
    // naming the file, with nothing discarded.
    org.junit.jupiter.api.Assumptions.assumeTrue(
        dir.getFileSystem().supportedFileAttributeViews().contains("posix"));
    var root = dir.resolve("vectors");
    writeThree(root);
    var before = GenerationDirectory.listGenerationDirectories(root);
    var payload =
        root.resolve(FileFormat.generationDirName(GenerationDirectory.readCurrent(root)))
            .resolve(FileFormat.METADATA_FILE);
    Files.setPosixFilePermissions(
        payload, java.nio.file.attribute.PosixFilePermissions.fromString("---------"));
    org.junit.jupiter.api.Assumptions.assumeFalse(Files.isReadable(payload));
    try {
      org.assertj.core.api.Assertions.assertThatThrownBy(
              () -> VectorCollectionIndex.persistentIn(root, 2).close())
          .isInstanceOf(RuntimeException.class);
      assertThat(GenerationDirectory.listGenerationDirectories(root))
          .containsExactlyInAnyOrderElementsOf(before);
      assertThat(Files.exists(dir.resolve("vectors-damage"))).isFalse();
    } finally {
      Files.setPosixFilePermissions(
          payload, java.nio.file.attribute.PosixFilePermissions.fromString("rw-r--r--"));
    }
    try (var restored = VectorCollectionIndex.persistentIn(root, 2)) {
      assertThat(restored.size()).isEqualTo(3);
    }
  }

  @Test
  @DisplayName("an unreadable manifest (permission) fails the open loudly and deletes nothing")
  void permissionErrorIsNotDamage(@TempDir Path dir) throws Exception {
    // Re-review probe R3 P2.
    org.junit.jupiter.api.Assumptions.assumeTrue(
        dir.getFileSystem().supportedFileAttributeViews().contains("posix"));
    var root = dir.resolve("vectors");
    writeThree(root);
    var before = GenerationDirectory.listGenerationDirectories(root);
    var none = java.nio.file.attribute.PosixFilePermissions.fromString("---------");
    var readWrite = java.nio.file.attribute.PosixFilePermissions.fromString("rw-r--r--");
    for (var number : before) {
      Files.setPosixFilePermissions(
          root.resolve(FileFormat.generationDirName(number)).resolve(FileFormat.MANIFEST_FILE),
          none);
    }
    // A superuser reads through mode 000, and then there is nothing to test.
    org.junit.jupiter.api.Assumptions.assumeFalse(
        Files.isReadable(
            root.resolve(FileFormat.generationDirName(before.getFirst()))
                .resolve(FileFormat.MANIFEST_FILE)));
    try {
      org.assertj.core.api.Assertions.assertThatThrownBy(
              () -> VectorCollectionIndex.persistentIn(root, 2).close())
          .hasStackTraceContaining("nothing was deleted");
      assertThat(GenerationDirectory.listGenerationDirectories(root))
          .containsExactlyInAnyOrderElementsOf(before);
      assertThat(Files.exists(dir.resolve("vectors-damage"))).isFalse();
    } finally {
      for (var number : before) {
        Files.setPosixFilePermissions(
            root.resolve(FileFormat.generationDirName(number)).resolve(FileFormat.MANIFEST_FILE),
            readWrite);
      }
    }
    try (var restored = VectorCollectionIndex.persistentIn(root, 2)) {
      assertThat(restored.size()).isEqualTo(3);
      assertThat(restored.diagnostics()).containsEntry("damageRecoveries", "0");
    }
  }

  @Test
  @DisplayName("a bit flip in gen-0's version word is damage, not a foreign format")
  void corruptVersionWordIsDamage(@TempDir Path dir) throws Exception {
    // Re-review probe R3 P3a.
    var root = dir.resolve("vectors");
    VectorCollectionIndex.persistentIn(root, 2).close();
    var manifest = root.resolve(FileFormat.generationDirName(0)).resolve(FileFormat.MANIFEST_FILE);
    var bytes = Files.readAllBytes(manifest);
    bytes[7] ^= 0x01; // the version word's high byte
    Files.write(manifest, bytes);

    try (var reopened = VectorCollectionIndex.persistentIn(root, 2)) {
      assertThat(reopened.diagnostics()).containsEntry("damageRecoveries", "1");
    }
    try (var again = VectorCollectionIndex.persistentIn(root, 2)) {
      assertThat(again.diagnostics()).containsEntry("damageRecoveries", "0");
    }
  }

  @Test
  @DisplayName("newest version word flipped, predecessor's metadata flipped: damage, opens twice")
  void corruptVersionWordAndPredecessorIsDamage(@TempDir Path dir) throws Exception {
    // Re-review probe R3 P3b.
    var root = dir.resolve("vectors");
    writeThree(root);
    var retained = GenerationDirectory.listGenerationDirectories(root).stream().sorted().toList();
    var newest =
        root.resolve(FileFormat.generationDirName(retained.getLast()))
            .resolve(FileFormat.MANIFEST_FILE);
    var bytes = Files.readAllBytes(newest);
    bytes[7] ^= 0x01;
    Files.write(newest, bytes);
    corruptMetadata(root.resolve(FileFormat.generationDirName(retained.getFirst())));

    try (var reopened = VectorCollectionIndex.persistentIn(root, 2)) {
      assertThat(reopened.diagnostics()).containsEntry("damageRecoveries", "1");
      assertThat(reopened.size()).isZero();
    }
    try (var again = VectorCollectionIndex.persistentIn(root, 2)) {
      assertThat(again.diagnostics()).containsEntry("damageRecoveries", "0");
    }
  }

  @Test
  @DisplayName("an intact manifest of another format version is refused, not discarded")
  void foreignFormatIsNotDiscarded(@TempDir Path dir) throws Exception {
    var root = dir.resolve("vectors");
    try (var index = VectorCollectionIndex.persistentIn(root, 2)) {
      index.upsert(record("m0"), new float[] {1, 0});
      index.commit();
    }
    var before = GenerationDirectory.listGenerationDirectories(root);
    // What a newer vectors build writes: version 6, with its self-CRC recomputed, so the manifest
    // is
    // intact and only its format is unknown here.
    for (var number : before) {
      var file =
          root.resolve(FileFormat.generationDirName(number)).resolve(FileFormat.MANIFEST_FILE);
      var bytes = Files.readAllBytes(file);
      var buffer = java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN);
      buffer.putInt(4, FileFormat.VERSION_MANIFEST + 1);
      var crc = new java.util.zip.CRC32();
      crc.update(bytes, 0, Manifest.SELF_CRC_OFFSET);
      buffer.putInt(Manifest.SELF_CRC_OFFSET, (int) crc.getValue());
      Files.write(file, bytes);
    }
    assertThat(VectorCollectionIndex.foreignFormat(root, before)).isTrue();

    org.assertj.core.api.Assertions.assertThatThrownBy(
            () -> VectorCollectionIndex.persistentIn(root, 2).close())
        .hasStackTraceContaining("format version");
    assertThat(GenerationDirectory.listGenerationDirectories(root))
        .containsExactlyInAnyOrderElementsOf(before);
    assertThat(Files.exists(dir.resolve("vectors-damage"))).isFalse();
  }

  /** Every regular file under {@code root} whose raw bytes contain {@code text} as UTF-8. */
  static java.util.List<Path> filesContaining(Path root, String text) throws IOException {
    var needle = text.getBytes(java.nio.charset.StandardCharsets.UTF_8);
    try (var walk = Files.walk(root)) {
      return walk.filter(Files::isRegularFile).filter(file -> contains(file, needle)).toList();
    }
  }

  private static boolean contains(Path file, byte[] needle) {
    byte[] bytes;
    try {
      bytes = Files.readAllBytes(file);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    for (var i = 0; i + needle.length <= bytes.length; i++) {
      if (java.util.Arrays.equals(bytes, i, i + needle.length, needle, 0, needle.length)) {
        return true;
      }
    }
    return false;
  }

  @Test
  @DisplayName("searches running while generations are pruned stay correct")
  void searchesDuringPruningStayCorrect(@TempDir Path dir) throws Exception {
    var root = dir.resolve("vectors");
    try (var index = VectorCollectionIndex.persistentIn(root, 2)) {
      index.upsert(record("anchor"), new float[] {1, 0});
      index.commit();
      var failures = new java.util.concurrent.atomic.AtomicReference<Throwable>();
      var searches = new java.util.concurrent.atomic.AtomicInteger();
      var stop = new java.util.concurrent.atomic.AtomicBoolean();
      var reader =
          Thread.ofPlatform()
              .start(
                  () -> {
                    while (!stop.get() && failures.get() == null) {
                      try {
                        var top = index.search(new float[] {1, 0}, 1, MemoryFilter.any());
                        if (top.isEmpty() || !"anchor".equals(top.getFirst().id())) {
                          failures.set(new AssertionError("search returned " + top));
                        }
                        searches.incrementAndGet();
                      } catch (Throwable t) {
                        failures.set(t);
                      }
                    }
                  });
      // Commits across several pruner ticks, so generations the reader may hold are reclaimed
      // while it reads.
      var until = System.currentTimeMillis() + 4 * VectorCollectionIndex.PRUNE_INTERVAL.toMillis();
      var i = 0;
      while (System.currentTimeMillis() < until) {
        index.upsert(record("m" + i), new float[] {0, 1 + i});
        index.commit();
        i++;
      }
      stop.set(true);
      reader.join();
      assertThat(failures.get()).isNull();
      assertThat(searches.get()).isPositive();
      assertThat(awaitAtMost(root, VectorCollectionIndex.RETAINED_GENERATIONS))
          .isLessThanOrEqualTo(VectorCollectionIndex.RETAINED_GENERATIONS);
    }
  }
}
