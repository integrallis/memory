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

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import com.integrallis.memory.store.vectors.VectorCollectionIndex;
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
 * #339 on the composition the server runs: {@link MemoryStore} over the persistent vectors
 * collection.
 *
 * <p>Every commit with staged work writes a whole new generation of the collection, and on main
 * every touching recall had staged work: the touch re-published each returned record, unchanged, to
 * the vector index. A recall now writes no generation; a write still writes exactly one, before it
 * returns, so nothing about write durability changed.
 */
class VectorCommitCadenceTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");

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
            VectorCollectionIndex.persistentIn(root, 2),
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
}
