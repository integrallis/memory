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
package com.integrallis.memory.server;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.FileDocumentStore;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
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
 * #339 on the vector index the server opens: {@link MemoryServerConfig#vectorsIndex} over a data
 * directory, the persistent vectors collection, under a {@link MemoryStore}.
 *
 * <p>Every commit with staged work writes a whole new generation of the collection, and on main
 * every touching recall had staged work: the touch re-published each returned record, unchanged, to
 * the vector index. A recall now writes no generation; a write still writes exactly one, before it
 * returns, so nothing about write durability changed. And a collection whose retained generations
 * are all damaged is discarded and rebuilt from the document store rather than opening silently
 * empty.
 */
class VectorCommitCadenceTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");

  /** Two-dimensional, declaring no identity: the server opens such a collection by dimension. */
  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          return new float[] {1, text.length()};
        }

        @Override
        public int dimension() {
          return 2;
        }
      };

  private static long newestGeneration(Path root) {
    try (var entries = Files.list(root)) {
      return entries
          .map(p -> p.getFileName().toString())
          .filter(name -> name.startsWith("gen-"))
          .mapToLong(name -> Long.parseLong(name.substring("gen-".length())))
          .max()
          .orElse(-1L);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static long generationCount(Path root) {
    try (var entries = Files.list(root)) {
      return entries.filter(p -> p.getFileName().toString().startsWith("gen-")).count();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static MemoryRecord record(String id, String content) {
    return MemoryRecord.create(id, SCOPE, MemoryType.SEMANTIC, content, Map.of(), T0);
  }

  @Test
  @DisplayName("a touching recall writes no vector generation; a write writes exactly one")
  void recallWritesNoGeneration(@TempDir Path dir) {
    var root = dir.resolve("vectors");
    try (var store =
        new MemoryStore(
            new InMemoryDocumentStore(),
            MemoryServerConfig.vectorsIndex(EMBEDDER, 2, dir.toString(), false),
            new Bm25TextIndex())) {
      store.remember(record("a", "jordan lives in berlin"), new float[] {1, 0});
      store.remember(record("b", "jordan works at acme"), new float[] {0, 1});
      var afterWrites = newestGeneration(root);

      for (var i = 1; i <= 5; i++) {
        var now = T0.plusSeconds(i);
        assertThat(store.recall(SCOPE, new float[] {1, 0.1f}, 2, MemoryFilter.any(), now))
            .hasSize(2);
        assertThat(store.recall(SCOPE, "berlin", new float[] {1, 0}, 2, MemoryFilter.any(), now))
            .isNotEmpty();
      }
      assertThat(newestGeneration(root)).isEqualTo(afterWrites);
      // The touches were recorded where reads come from.
      assertThat(store.get(SCOPE, "a").orElseThrow().accessCount()).isEqualTo(10L);

      store.remember(record("c", "jordan has a dog"), new float[] {1, 1});
      assertThat(newestGeneration(root)).isEqualTo(afterWrites + 1);
    }
  }

  @Test
  @DisplayName("damaged retained generations: discarded, rebuilt from the records, writes go on")
  void damagedGenerationsRebuildFromTheDocumentStore(@TempDir Path dir) throws Exception {
    var root = dir.resolve("vectors");
    var log = dir.resolve("memories.log");
    try (var store =
        new MemoryStore(
            new FileDocumentStore(log),
            MemoryServerConfig.vectorsIndex(EMBEDDER, 2, dir.toString(), false),
            new Bm25TextIndex())) {
      for (var i = 0; i < 6; i++) {
        store.remember(record("m" + i, "memory number " + i), EMBEDDER.embed("memory number " + i));
      }
    }
    // Closing after those writes pruned to the retained generations, the state the review
    // reproduced: gen-0
    // gone, so vectors' recovery has nothing to fail on and bootstraps an empty collection.
    try (var reopened = MemoryServerConfig.vectorsIndex(EMBEDDER, 2, dir.toString(), false)) {
      assertThat(generationCount(root)).isLessThanOrEqualTo(2);
    }
    try (var generations = Files.list(root)) {
      for (var generation : generations.toList()) {
        if (generation.getFileName().toString().startsWith("gen-")) {
          Files.write(generation.resolve("manifest.bin"), new byte[64]);
        }
      }
    }

    var index = MemoryServerConfig.vectorsIndex(EMBEDDER, 2, dir.toString(), false);
    try (var store = new MemoryStore(new FileDocumentStore(log), index, new Bm25TextIndex())) {
      assertThat(index.diagnostics()).containsEntry("damageRecoveries", "1");
      assertThat(Path.of(index.diagnostics().get("damageReport"))).isRegularFile();
      // No discarded generation's text is left anywhere but the document store, which erasure
      // reaches (#339 review B2).
      try (var walk = Files.walk(dir)) {
        for (var file : walk.filter(Files::isRegularFile).toList()) {
          if (!file.equals(log)) {
            assertThat(Files.readString(file, java.nio.charset.StandardCharsets.ISO_8859_1))
                .as(file.toString())
                .doesNotContain("memory number");
          }
        }
      }
      // What the server's boot does (MemoryServerConfig: reindexAll when there is a data
      // directory): every record the document store holds goes back into the rebuilt index.
      assertThat(store.reindex(store.segments(), EMBEDDER::embed)).isEqualTo(6);
      assertThat(index.size()).isEqualTo(6);
      assertThat(store.recall(SCOPE, EMBEDDER.embed("memory number 3"), 6, MemoryFilter.any(), T0))
          .extracting(MemoryRecord::id)
          .containsExactlyInAnyOrder("m0", "m1", "m2", "m3", "m4", "m5");
      // Past every generation number the damaged collection used.
      for (var i = 0; i < 10; i++) {
        store.remember(record("n" + i, "later " + i), EMBEDDER.embed("later " + i));
      }
      assertThat(index.size()).isEqualTo(16);
    }
  }
}
