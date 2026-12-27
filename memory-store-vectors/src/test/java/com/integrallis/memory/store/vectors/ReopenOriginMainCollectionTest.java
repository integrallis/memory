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

import static com.integrallis.memory.store.vectors.OriginMainCollectionFixture.ACME;
import static com.integrallis.memory.store.vectors.OriginMainCollectionFixture.ACME_X;
import static com.integrallis.memory.store.vectors.OriginMainCollectionFixture.DIMENSION;
import static com.integrallis.memory.store.vectors.OriginMainCollectionFixture.GLOBEX;
import static com.integrallis.memory.store.vectors.OriginMainCollectionFixture.GLOBEX_X;
import static com.integrallis.memory.store.vectors.OriginMainCollectionFixture.GLOBEX_Y;
import static com.integrallis.memory.store.vectors.OriginMainCollectionFixture.T0;
import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.FileDocumentStore;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * #500: a store written by origin/main (see {@link OriginMainCollectionFixture}) keeps working
 * after the indexes are keyed by segment and id. Its collection holds documents under bare ids, and
 * Acme's {@code x} had already replaced Globex's. Reopened and reindexed as the server does at
 * startup, every tenant must recall its own records, Globex's {@code x} included, and keep them
 * after Acme is erased and after a second reopen.
 */
class ReopenOriginMainCollectionTest {

  @TempDir Path dir;

  @BeforeEach
  void copyTheFixture() throws IOException, URISyntaxException {
    var source =
        Path.of(
                getClass()
                    .getClassLoader()
                    .getResource(
                        OriginMainCollectionFixture.RESOURCE
                            + "/"
                            + OriginMainCollectionFixture.LOG)
                    .toURI())
            .getParent();
    try (var files = Files.walk(source)) {
      files.forEach(
          from -> {
            var to = dir.resolve(source.relativize(from).toString());
            try {
              if (Files.isDirectory(from)) {
                Files.createDirectories(to);
              } else {
                Files.copy(from, to);
              }
            } catch (IOException e) {
              throw new UncheckedIOException(e);
            }
          });
    }
    // Preserve the historical bare-ID payloads; only migrate the copied manifest format.
    assertThat(
            com.integrallis.vectors.db.storage.ManifestMigration.migrate(
                dir.resolve(OriginMainCollectionFixture.VECTORS)))
        .hasSize(2)
        .allSatisfy(
            result ->
                assertThat(result.outcome())
                    .isEqualTo(
                        com.integrallis.vectors.db.storage.ManifestMigration.Outcome.MIGRATED));
  }

  private MemoryStore open() {
    var store =
        new MemoryStore(
            new FileDocumentStore(dir.resolve(OriginMainCollectionFixture.LOG)),
            VectorCollectionIndex.persistentIn(
                dir.resolve(OriginMainCollectionFixture.VECTORS), DIMENSION),
            new Bm25TextIndex(),
            RetrievalSettings.defaults().semanticOnly());
    store.reindex(List.of(ACME, GLOBEX), OriginMainCollectionFixture::embed);
    return store;
  }

  private static List<String> recall(MemoryStore store, MemoryScope scope, String text) {
    return store
        .recall(
            scope,
            OriginMainCollectionFixture.embed(text),
            1,
            MemoryFilter.any(),
            T0.plusSeconds(60))
        .stream()
        .map(MemoryRecord::content)
        .toList();
  }

  private static void everyTenantRecallsItsOwn(MemoryStore store, String when) {
    assertThat(recall(store, ACME, ACME_X)).as("acme's x %s", when).containsExactly(ACME_X);
    assertThat(recall(store, GLOBEX, GLOBEX_X))
        .as("globex's x, replaced in the old collection by acme's, %s", when)
        .containsExactly(GLOBEX_X);
    assertThat(recall(store, GLOBEX, GLOBEX_Y)).as("globex's y %s", when).containsExactly(GLOBEX_Y);
  }

  @Test
  void aStoreWrittenByOriginMainRecallsEveryTenantsRecordsAfterReopen() {
    try (var store = open()) {
      everyTenantRecallsItsOwn(store, "after reopening");
    }
    try (var store = open()) {
      everyTenantRecallsItsOwn(store, "after a second reopen");
    }
  }

  @Test
  void erasingOneTenantOfAnOriginMainStoreLeavesTheOther() {
    try (var store = open()) {
      store.erase(ACME, "dsar-acme", T0.plusSeconds(30), "dpo@acme", true);
      assertThat(recall(store, ACME, ACME_X)).as("acme after its erasure").isEmpty();
      assertThat(recall(store, GLOBEX, GLOBEX_X)).as("globex's x").containsExactly(GLOBEX_X);
      assertThat(recall(store, GLOBEX, GLOBEX_Y)).as("globex's y").containsExactly(GLOBEX_Y);
    }
    try (var store = open()) {
      assertThat(recall(store, ACME, ACME_X)).as("acme after reopen").isEmpty();
      assertThat(recall(store, GLOBEX, GLOBEX_X))
          .as("globex's x after reopen")
          .containsExactly(GLOBEX_X);
    }
  }

  /**
   * Before any reindex, the index reads the bare-id documents for the segment their {@code
   * _segment} column names, and never for another segment holding the same id.
   */
  @Test
  void theIndexReadsBareIdDocumentsForTheirOwnSegmentOnly() {
    try (var index =
        VectorCollectionIndex.persistentIn(
            dir.resolve(OriginMainCollectionFixture.VECTORS), DIMENSION)) {
      assertThat(index.contains(ACME, "x")).as("acme's bare x").isTrue();
      assertThat(index.contains(GLOBEX, "x")).as("globex's x, replaced on main").isFalse();
      assertThat(index.contains(GLOBEX, "y")).isTrue();
      assertThat(index.vectorOf(ACME, "x").orElseThrow())
          .containsExactly(OriginMainCollectionFixture.embed(ACME_X));
      assertThat(index.vectorOf(GLOBEX, "x")).isEmpty();
      assertThat(
              index.search(
                  OriginMainCollectionFixture.embed(GLOBEX_Y),
                  5,
                  MemoryFilter.any().inScope(GLOBEX)))
          .extracting(com.integrallis.memory.api.query.ScoredId::id)
          .containsExactly("y");
      var acmeX =
          MemoryRecord.create(
              "x",
              ACME,
              com.integrallis.memory.api.model.MemoryType.SEMANTIC,
              ACME_X,
              java.util.Map.of(),
              T0);
      assertThat(index.needsRefresh(acmeX)).as("a bare-id document needs a rewrite").isTrue();
      assertThat(index.delete(GLOBEX, "x")).as("globex holds no x here").isFalse();
      assertThat(index.delete(ACME, "x")).isTrue();
      index.commit();
      assertThat(index.contains(ACME, "x")).isFalse();
      assertThat(index.contains(GLOBEX, "y")).isTrue();
    }
  }
}
