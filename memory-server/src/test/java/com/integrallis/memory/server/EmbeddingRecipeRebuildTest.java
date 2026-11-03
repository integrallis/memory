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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.inference.EmbedderIdentity;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.store.vectors.EmbeddingSpaceMismatchException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The server's half of #34: a data directory built under one embedder refuses another at boot, and
 * {@code memory.server.vectors.rebuild=true} is the documented, full way to change models.
 *
 * <p>Driven through {@link MemoryServerConfig#vectorsIndex} — the method the {@code memory} bean
 * calls — and the facade's {@code reindexAll}, which is what the bean runs after it, so the rebuild
 * tested here is the rebuild a deployment gets.
 */
class EmbeddingRecipeRebuildTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final Principal SELF = Principal.user("jordan", "acme");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");

  /** A deterministic embedder that names itself, so two of them are two models. */
  private static Embedder model(String coordinate, int seed) {
    return new Embedder() {
      @Override
      public float[] embed(String text) {
        var vector = new float[8];
        vector[Math.floorMod(text.hashCode() + seed, 8)] = 1;
        return vector;
      }

      @Override
      public int dimension() {
        return 8;
      }

      @Override
      public Optional<EmbedderIdentity> identity() {
        return Optional.of(EmbedderIdentity.ofCoordinate(coordinate));
      }
    };
  }

  private static final Embedder A = model("org.example:model-a:1.0.0", 0);
  private static final Embedder B = model("org.example:model-b:1.0.0", 3);

  private static Memory open(Embedder embedder, Path dir, boolean rebuild) {
    var index = MemoryServerConfig.vectorsIndex(embedder, 8, dir.toString(), rebuild);
    return Memory.builder().embedder(embedder).persistentIn(dir).vectorIndex(index).build();
  }

  private static void remember(Memory memory, String id, String content) {
    memory.remember(
        SELF,
        MemoryRecord.create(id, JORDAN, "semantic", content, Map.of("authority", "AGENT"), T0));
  }

  @Test
  @DisplayName("a data directory built under A refuses B at boot, naming both and the rebuild flag")
  void bootRefusesAnotherModel(@TempDir Path dir) {
    try (var memory = open(A, dir, false)) {
      remember(memory, "m1", "Jordan prefers email.");
    }

    assertThatThrownBy(() -> MemoryServerConfig.vectorsIndex(B, 8, dir.toString(), false))
        .isInstanceOf(IllegalStateException.class)
        .hasCauseInstanceOf(EmbeddingSpaceMismatchException.class)
        .hasMessageContaining("org.example:model-a 1.0.0")
        .hasMessageContaining("org.example:model-b 1.0.0")
        .hasMessageContaining("memory.server.vectors.rebuild=true");
  }

  @Test
  @DisplayName("rebuild deletes the whole index, re-embeds every record under B, and keeps them")
  void rebuildReembedsEverything(@TempDir Path dir) {
    try (var memory = open(A, dir, false)) {
      remember(memory, "m1", "Jordan prefers email.");
      remember(memory, "m2", "Jordan lives in Lisbon.");
      remember(memory, "m3", "Jordan works at Acme.");
    }

    try (var rebuilt = open(B, dir, true)) {
      // Before the reindex the new index is empty: not one of A's vectors survived into B's space.
      assertThat(rebuilt.engine().embeddingSpace()).containsEntry("model", "org.example:model-b");
      // Every record, not a subset: the records are in the document store, the index held none.
      assertThat(rebuilt.reindexAll()).isEqualTo(3);
      assertThat(rebuilt.get(SELF, JORDAN, "m2")).isPresent();
      assertThat(rebuilt.recall(SELF, JORDAN, "Jordan lives in Lisbon.", 3))
          .extracting(MemoryRecord::id)
          .contains("m2");
    }

    // The next ordinary boot under B opens the rebuilt index and has nothing left to re-embed.
    try (var reopened = open(B, dir, false)) {
      assertThat(reopened.reindexAll()).isZero();
    }
    // And A is now the stranger.
    assertThatThrownBy(() -> MemoryServerConfig.vectorsIndex(A, 8, dir.toString(), false))
        .hasCauseInstanceOf(EmbeddingSpaceMismatchException.class);
  }

  @Test
  @DisplayName("rebuild with an embedder that declares no identity is refused")
  void rebuildNeedsAnIdentity(@TempDir Path dir) {
    Embedder anonymous = text -> new float[8];

    assertThatThrownBy(() -> MemoryServerConfig.vectorsIndex(anonymous, 8, dir.toString(), true))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("declares its model identity");
  }

  @Test
  @DisplayName(
      "in memory, the index records the embedder's recipe; anonymous embedders record none")
  void inMemoryIndexRecordsTheRecipe() {
    try (var index = MemoryServerConfig.vectorsIndex(A, 8, "", false)) {
      assertThat(index.embeddingSpace()).containsEntry("model", "org.example:model-a");
    }
    try (var index = MemoryServerConfig.vectorsIndex(text -> new float[8], 8, null, false)) {
      assertThat(index.embeddingSpace()).isEmpty();
    }
  }
}
