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

import com.integrallis.vectors.core.Document;
import com.integrallis.vectors.core.SimilarityFunction;
import com.integrallis.vectors.db.VectorCollection;
import com.integrallis.vectors.db.storage.Checksums;
import com.integrallis.vectors.db.storage.FileFormat;
import com.integrallis.vectors.db.storage.GenerationDirectory;
import com.integrallis.vectors.db.storage.Manifest;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Memory's recovery decisions must include every immutable Vectors payload part. */
class SegmentedGenerationValidationTest {
  @TempDir Path directory;

  @Test
  void intactSegmentedGenerationOpensThroughMemory() throws Exception {
    Path root = directory.resolve("vectors");
    long number = writeSegmented(root);
    assertThat(VectorCollectionIndex.readable(generation(root, number), number)).isNull();
    try (var index = VectorCollectionIndex.persistentIn(root, 3)) {
      assertThat(index.size()).isEqualTo(2);
    }
  }

  @ParameterizedTest
  @CsvSource({
    "vectors,missing", "vectors,corrupt", "vectors,truncated", "vectors,trailing",
    "metadata,missing", "metadata,corrupt", "metadata,truncated", "metadata,trailing"
  })
  void damagedNewestPartIsRefusedWithoutAdoptingOrDeletingIt(String kind, String damage)
      throws Exception {
    Path root = directory.resolve("vectors");
    long number = writeSegmented(root);
    Path snapshot = generation(root, number);
    Path part = snapshot.resolve(kind + "-part-01.bin");
    byte[] original = Files.readAllBytes(part);
    var generations = GenerationDirectory.listGenerationDirectories(root);
    switch (damage) {
      case "missing" -> Files.delete(part);
      case "corrupt" -> {
        byte[] changed = original.clone();
        changed[changed.length - 1] ^= 1;
        Files.write(part, changed);
      }
      case "truncated" -> Files.write(part, java.util.Arrays.copyOf(original, original.length - 1));
      case "trailing" -> Files.write(part, new byte[] {0}, StandardOpenOption.APPEND);
      default -> throw new AssertionError(damage);
    }
    assertThatThrownBy(() -> VectorCollectionIndex.persistentIn(root, 3).close())
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("fail content validation")
        .hasMessageContaining("Nothing was deleted");
    assertThat(VectorCollectionIndex.readable(snapshot, number))
        .contains(part.getFileName().toString());
    assertThat(GenerationDirectory.listGenerationDirectories(root))
        .containsExactlyInAnyOrderElementsOf(generations);
    assertThat(directory.resolve("vectors-damage")).doesNotExist();
    Files.write(part, original);
    try (var index = VectorCollectionIndex.persistentIn(root, 3)) {
      assertThat(index.size()).isEqualTo(2);
    }
  }

  @ParameterizedTest
  @CsvSource({"vectors,true", "metadata,true", "vectors,false", "metadata,false"})
  void unreadablePayloadIsAnIoFailureAndNeverProvenCorruption(String kind, boolean partFile)
      throws Exception {
    Assumptions.assumeTrue(
        directory.getFileSystem().supportedFileAttributeViews().contains("posix"));
    Path root = directory.resolve("vectors");
    long number = writeSegmented(root);
    Path snapshot = generation(root, number);
    Path part = snapshot.resolve(kind + (partFile ? "-part-01.bin" : ".bin"));
    var originalPermissions = Files.getPosixFilePermissions(part);
    var generations = GenerationDirectory.listGenerationDirectories(root);
    try {
      Files.setPosixFilePermissions(part, PosixFilePermissions.fromString("---------"));
      Assumptions.assumeFalse(Files.isReadable(part));
      assertThatThrownBy(() -> VectorCollectionIndex.persistentIn(root, 3).close())
          .hasStackTraceContaining("nothing was deleted");
      assertThatThrownBy(() -> VectorCollectionIndex.readable(snapshot, number))
          .isInstanceOf(UncheckedIOException.class)
          .hasMessageContaining(part.getFileName().toString());
      assertThat(GenerationDirectory.listGenerationDirectories(root))
          .containsExactlyInAnyOrderElementsOf(generations);
      assertThat(directory.resolve("vectors-damage")).doesNotExist();
    } finally {
      Files.setPosixFilePermissions(part, originalPermissions);
    }
    try (var index = VectorCollectionIndex.persistentIn(root, 3)) {
      assertThat(index.size()).isEqualTo(2);
    }
  }

  @ParameterizedTest
  @CsvSource({
    "vectors,header",
    "vectors,rows",
    "vectors,extent",
    "vectors,trailing",
    "vectors,oversized",
    "metadata,header",
    "metadata,rows",
    "metadata,trailing",
    "metadata,oversized"
  })
  void checksumValidButMalformedDescriptorCannotBeAdopted(String kind, String damage)
      throws Exception {
    Path root = directory.resolve("vectors");
    long number = writeSegmented(root);
    Path snapshot = generation(root, number);
    Path descriptor = snapshot.resolve(kind + ".bin");
    byte[] original = Files.readAllBytes(descriptor);
    byte[] originalManifest = Files.readAllBytes(snapshot.resolve(FileFormat.MANIFEST_FILE));
    byte[] changed = original.clone();
    var data = ByteBuffer.wrap(changed).order(ByteOrder.LITTLE_ENDIAN);
    switch (damage) {
      case "header" -> data.putInt(0, 0);
      case "rows" -> data.putInt(16, 2);
      case "extent" -> data.putLong(20, 65);
      case "trailing" -> changed = java.util.Arrays.copyOf(original, original.length + 1);
      case "oversized" -> changed = java.util.Arrays.copyOf(original, 1024);
      default -> throw new AssertionError(damage);
    }
    Files.write(descriptor, changed);
    byte[] manifest = originalManifest.clone();
    var header = ByteBuffer.wrap(manifest).order(ByteOrder.LITTLE_ENDIAN);
    int lengthOffset = kind.equals("vectors") ? 56 : 72;
    header.putLong(lengthOffset, changed.length);
    header.putLong(lengthOffset + 8, Checksums.ofBytes(changed));
    header.putInt(
        Manifest.SELF_CRC_OFFSET, (int) Checksums.ofBytes(manifest, 0, Manifest.SELF_CRC_OFFSET));
    Files.write(snapshot.resolve(FileFormat.MANIFEST_FILE), manifest);
    var generations = GenerationDirectory.listGenerationDirectories(root);
    assertThatThrownBy(() -> VectorCollectionIndex.persistentIn(root, 3).close())
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("fail content validation")
        .hasMessageContaining("Nothing was deleted");
    assertThat(VectorCollectionIndex.readable(snapshot, number))
        .contains(descriptor.getFileName().toString());
    assertThat(GenerationDirectory.listGenerationDirectories(root))
        .containsExactlyInAnyOrderElementsOf(generations);
    assertThat(directory.resolve("vectors-damage")).doesNotExist();
    Files.write(descriptor, original);
    Files.write(snapshot.resolve(FileFormat.MANIFEST_FILE), originalManifest);
    try (var index = VectorCollectionIndex.persistentIn(root, 3)) {
      assertThat(index.size()).isEqualTo(2);
    }
  }

  private static long writeSegmented(Path root) throws IOException {
    long number;
    try (var collection =
        VectorCollection.builder()
            .dimension(3)
            .metric(SimilarityFunction.COSINE)
            .storagePath(root)
            .replicateTo(event -> {})
            .build()) {
      collection.add(Document.of("first", new float[] {1, 0, 0}, "first"));
      collection.commit();
      collection.add(Document.of("second", new float[] {0, 1, 0}, "second"));
      collection.commit();
      number = collection.generationNumber();
    }
    assertThat(generation(root, number).resolve("vectors-part-01.bin"))
        .as("qualification requires the immutable-segment writer")
        .exists();
    return number;
  }

  private static Path generation(Path root, long number) {
    return root.resolve(FileFormat.generationDirName(number));
  }
}
