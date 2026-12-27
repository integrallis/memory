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

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.query.ScoredId;
import com.integrallis.vectors.db.GenerationSync;
import com.integrallis.vectors.db.storage.FileFormat;
import com.integrallis.vectors.db.storage.GenerationDirectory;
import com.integrallis.vectors.db.storage.ManifestMigration;
import com.integrallis.vectors.storage.backend.LocalFileStorageBackend;
import com.integrallis.vectors.storage.backend.StorageBackend;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.ZipInputStream;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Upgrade actual released-v5 bytes without rewriting published immutable generations. */
class LegacyGenerationUpgradeTest {
  private static final MemoryScope SCOPE = MemoryScope.of("tenant", "person");
  private static final Embedder EMBEDDER =
      new Embedder() {
        public float[] embed(String text) {
          return new float[] {1, 0, 0};
        }

        public int dimension() {
          return 3;
        }
      };
  @TempDir Path directory;

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void explicitOfflineMigrationAndFreshCheckpointAllowColdRestore(boolean incremental)
      throws Exception {
    unpack(incremental);
    var backend = new LocalFileStorageBackend(directory.resolve("bucket"));
    var originalObjects = snapshot(backend);
    Path working = directory.resolve("working");
    Path vectors = working.resolve("vectors");
    var originalGenerations = GenerationDirectory.listGenerationDirectories(vectors);
    assertThatThrownBy(() -> VectorCollectionIndex.persistentIn(vectors, 3).close())
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("Nothing was deleted");
    assertThat(GenerationDirectory.listGenerationDirectories(vectors))
        .containsExactlyInAnyOrderElementsOf(originalGenerations);
    assertThat(directory.resolve("working/vectors-damage")).doesNotExist();
    assertThat(ManifestMigration.inspect(vectors))
        .allSatisfy(
            result -> {
              assertThat(result.fromVersion()).isEqualTo(5);
              assertThat(result.outcome()).isEqualTo(ManifestMigration.Outcome.NEEDS_MIGRATION);
            });
    assertThat(ManifestMigration.migrate(vectors))
        .allSatisfy(
            result -> assertThat(result.outcome()).isEqualTo(ManifestMigration.Outcome.MIGRATED));
    for (var number : originalGenerations) {
      assertThat(
              vectors.resolve(FileFormat.generationDirName(number)).resolve("manifest.bin.v5.bak"))
          .exists();
    }
    assertUnchanged(backend, originalObjects);

    // Reopening the migrated working copy alone does not make an old remote checkpoint readable.
    assertThatThrownBy(
            () -> {
              try (var cold =
                  floor(backend, directory.resolve("cold-before"), incremental).open()) {
                try {
                  cold.vectorIndex(EMBEDDER);
                } finally {
                  cold.abandon();
                }
              }
            })
        .hasStackTraceContaining("version");
    assertUnchanged(backend, originalObjects);

    long oldRemote = GenerationSync.currentGeneration(backend, "scope/vectors/");
    try (var upgraded = floor(backend, working, incremental).open();
        var index = (VectorCollectionIndex) upgraded.vectorIndex(EMBEDDER).orElseThrow()) {
      assertLegacyState(upgraded, index);
      // A new generation number preserves the identity of the already-published v5 generation.
      index.compact();
      upgraded.commit();
      assertThat(index.storedGeneration()).isGreaterThan(oldRemote);
      assertThat(GenerationSync.currentGeneration(backend, "scope/vectors/"))
          .isEqualTo(index.storedGeneration());
      for (var entry : originalObjects.entrySet()) {
        if (entry.getKey().startsWith("scope/vectors/") && !entry.getKey().endsWith("/CURRENT")) {
          byte[] retained = backend.get(entry.getKey());
          if (retained != null) assertThat(retained).isEqualTo(entry.getValue());
        }
      }
      closeStores(upgraded);
    }
    try (var restored = floor(backend, directory.resolve("cold-after"), incremental).open();
        var index = (VectorCollectionIndex) restored.vectorIndex(EMBEDDER).orElseThrow()) {
      assertLegacyState(restored, index);
      String text = "after upgrade";
      restored.documentStore().put("third", text);
      index.upsert(
          MemoryRecord.create("third", SCOPE, MemoryType.SEMANTIC, text, Map.of(), Instant.EPOCH),
          new float[] {0, 0, 1});
      index.commit();
      restored.commit();
      assertThat(index.size()).isEqualTo(3);
      assertThat(vectors.getParent().resolve("vectors-damage")).doesNotExist();
      closeStores(restored);
    }
    try (var last = floor(backend, directory.resolve("cold-last"), incremental).open();
        var index = (VectorCollectionIndex) last.vectorIndex(EMBEDDER).orElseThrow()) {
      assertThat(index.size()).isEqualTo(3);
      assertThat(index.contains(SCOPE, "third")).isTrue();
      assertThat(last.documentStore().get("third")).contains("after upgrade");
      closeStores(last);
    }
  }

  private static ObjectStoreFloor.Builder floor(
      StorageBackend backend, Path working, boolean incremental) {
    return ObjectStoreFloor.builder(backend, "scope/", working)
        .incrementalVectors(incremental)
        .commitInterval(Duration.ZERO);
  }

  private static void assertLegacyState(ObjectStoreFloor floor, VectorCollectionIndex index) {
    assertThat(index.size()).isEqualTo(2);
    assertThat(index.search(new float[] {1, 0, 0}, 2, MemoryFilter.any().inScope(SCOPE)))
        .extracting(ScoredId::id)
        .containsExactly("first", "second");
    assertThat(floor.documentStore().get("first")).contains("legacy content first");
    assertThat(floor.documentStore().get("second")).contains("legacy content second");
    assertThat(floor.sessionStore().get("session")).contains("legacy session content");
  }

  private static Map<String, byte[]> snapshot(StorageBackend backend) throws Exception {
    Map<String, byte[]> result = new LinkedHashMap<>();
    for (String key : backend.list("scope/")) result.put(key, backend.get(key));
    return result;
  }

  private static void assertUnchanged(StorageBackend backend, Map<String, byte[]> before)
      throws Exception {
    assertThat(backend.list("scope/")).containsExactlyInAnyOrderElementsOf(before.keySet());
    for (var entry : before.entrySet())
      assertThat(backend.get(entry.getKey())).isEqualTo(entry.getValue());
  }

  private void unpack(boolean incremental) throws Exception {
    String name = "/format-v5/" + (incremental ? "incremental" : "full") + "-floor.zip";
    try (var bytes = getClass().getResourceAsStream(name);
        var zip = new ZipInputStream(java.util.Objects.requireNonNull(bytes, name))) {
      for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
        Path file = directory.resolve(entry.getName()).normalize();
        if (!file.startsWith(directory)) throw new java.io.IOException("invalid fixture path");
        Files.createDirectories(file.getParent());
        Files.copy(zip, file);
      }
    }
  }

  private static void closeStores(ObjectStoreFloor floor) {
    floor.documentStore().close();
    floor.sessionStore().close();
    floor.attachmentStore().close();
    floor.erasureLedger().close();
  }
}
