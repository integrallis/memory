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

import com.integrallis.memory.api.inference.EmbedderIdentity;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.vectors.core.EmbeddingRecipe;
import com.integrallis.vectors.core.SimilarityFunction;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * W5.3 (#34): a collection is bound to the recipe of the embedder that filled it, and refuses any
 * other at open.
 *
 * <p>Two models' vectors at the same dimension are mutually meaningless, and an index that knows
 * only the dimension mixes them without error: retrieval degrades and nothing fails. The refusal at
 * open is the only point at which that mistake is visible, so every way into a persistent
 * collection is exercised here — the same recipe, a different one, none at all, a collection that
 * predates recipes, and the explicit rebuild that is the one sanctioned way to change models.
 */
class EmbeddingSpaceIsolationTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");

  private static final EmbeddingRecipe A =
      EmbeddingRecipes.of(EmbedderIdentity.ofCoordinate("org.example:model-a:1.0.0"), 3);
  private static final EmbeddingRecipe B =
      EmbeddingRecipes.of(EmbedderIdentity.ofCoordinate("org.example:model-b:1.0.0"), 3);

  private static MemoryRecord record(String id, String content) {
    return MemoryRecord.create(id, SCOPE, MemoryType.SEMANTIC, content, Map.of(), T0);
  }

  private static void fill(VectorCollectionIndex index) {
    index.upsert(record("a", "jordan lives in berlin"), new float[] {1, 0, 0});
    index.upsert(record("b", "jordan works at acme"), new float[] {0, 1, 0});
    index.commit();
  }

  @Test
  @DisplayName("a collection built under marker A refuses an embedder B at open, naming both")
  void builtUnderARefusesB(@TempDir Path dir) {
    var root = dir.resolve("vectors");
    try (var index = VectorCollectionIndex.persistentIn(root, A)) {
      fill(index);
    }

    assertThatThrownBy(() -> VectorCollectionIndex.persistentIn(root, B))
        .isInstanceOfSatisfying(
            EmbeddingSpaceMismatchException.class,
            refusal -> {
              assertThat(refusal.stored()).contains(A);
              assertThat(refusal.requested()).contains(B);
            })
        .hasMessageContaining("org.example:model-a 1.0.0")
        .hasMessageContaining(A.recipeHash())
        .hasMessageContaining("org.example:model-b 1.0.0")
        .hasMessageContaining(B.recipeHash())
        .hasMessageContaining("rebuild");

    // The refusal changed nothing: the collection still opens under A with its vectors intact.
    try (var reopened = VectorCollectionIndex.persistentIn(root, A)) {
      assertThat(reopened.size()).isEqualTo(2);
      assertThat(reopened.recipe()).contains(A);
    }
  }

  @Test
  @DisplayName("the same recipe reopens a committed collection and reports it")
  void sameRecipeReopens(@TempDir Path dir) {
    var root = dir.resolve("vectors");
    try (var index = VectorCollectionIndex.persistentIn(root, A)) {
      fill(index);
    }

    try (var reopened = VectorCollectionIndex.persistentIn(root, A)) {
      assertThat(reopened.recipe()).contains(A);
      assertThat(reopened.search(new float[] {1, 0, 0}, 1, MemoryFilter.any()).getFirst().id())
          .isEqualTo("a");
      assertThat(reopened.embeddingSpace())
          .containsEntry("model", "org.example:model-a")
          .containsEntry("version", "1.0.0")
          .containsEntry("hash", A.recipeHash())
          .containsEntry("attestation", "DECLARED")
          .containsEntry("dimension", "3")
          .containsEntry("documentPrefix", "none")
          .containsEntry("queryPrefix", "none");
    }
  }

  @Test
  @DisplayName("an embedder that declares no identity is refused by a recorded collection")
  void anonymousOpenerRefused(@TempDir Path dir) {
    var root = dir.resolve("vectors");
    try (var index = VectorCollectionIndex.persistentIn(root, A)) {
      fill(index);
    }

    // vectors itself would keep the stored recipe and let the opener write: an opener that cannot
    // say which model it is would then fill A's space with whatever it has.
    assertThatThrownBy(() -> VectorCollectionIndex.persistentIn(root, 3))
        .isInstanceOfSatisfying(
            EmbeddingSpaceMismatchException.class,
            refusal -> {
              assertThat(refusal.stored()).contains(A);
              assertThat(refusal.requested()).isEmpty();
            })
        .hasMessageContaining("org.example:model-a 1.0.0")
        .hasMessageContaining("declares no identity");
  }

  @Test
  @DisplayName("a collection with vectors but no recorded recipe is refused, not adopted")
  void unrecordedCollectionWithVectorsRefused(@TempDir Path dir) {
    var root = dir.resolve("vectors");
    try (var legacy = VectorCollectionIndex.persistentIn(root, 3)) {
      fill(legacy);
    }

    assertThatThrownBy(() -> VectorCollectionIndex.persistentIn(root, A))
        .isInstanceOfSatisfying(
            EmbeddingSpaceMismatchException.class,
            refusal -> {
              assertThat(refusal.stored()).isEmpty();
              assertThat(refusal.requested()).contains(A);
            })
        .hasMessageContaining("no recorded recipe")
        .hasMessageContaining("org.example:model-a 1.0.0")
        .hasMessageContaining("rebuild");
  }

  @Test
  @DisplayName("an empty collection with no recorded recipe adopts the requested one")
  void emptyUnrecordedCollectionAdopts(@TempDir Path dir) {
    var root = dir.resolve("vectors");
    VectorCollectionIndex.persistentIn(root, 3).close();

    try (var index = VectorCollectionIndex.persistentIn(root, A)) {
      fill(index);
    }
    assertThatThrownBy(() -> VectorCollectionIndex.persistentIn(root, B))
        .isInstanceOf(EmbeddingSpaceMismatchException.class);
  }

  @Test
  @DisplayName("a recipe collection closed before any write still reopens (the vectors trap)")
  void closedBeforeFirstCommitReopens(@TempDir Path dir) {
    var root = dir.resolve("vectors");
    VectorCollectionIndex.persistentIn(root, A).close();

    try (var reopened = VectorCollectionIndex.persistentIn(root, A)) {
      assertThat(reopened.recipe()).contains(A);
      fill(reopened);
    }
    assertThatThrownBy(() -> VectorCollectionIndex.persistentIn(root, B))
        .isInstanceOf(EmbeddingSpaceMismatchException.class);
  }

  @Test
  @DisplayName("a recipe collection written to but never committed still reopens")
  void stagedButUncommittedReopens(@TempDir Path dir) {
    var root = dir.resolve("vectors");
    var index = VectorCollectionIndex.persistentIn(root, A);
    index.upsert(record("a", "jordan lives in berlin"), new float[] {1, 0, 0});
    index.close();

    try (var reopened = VectorCollectionIndex.persistentIn(root, A)) {
      assertThat(reopened.recipe()).contains(A);
    }
  }

  @Test
  @DisplayName("rebuild replaces the whole collection: empty, under the new recipe, A refused")
  void rebuildIsFullAndSwitchesTheSpace(@TempDir Path dir) {
    var root = dir.resolve("vectors");
    try (var index = VectorCollectionIndex.persistentIn(root, A)) {
      fill(index);
    }

    try (var rebuilt =
        VectorCollectionIndex.rebuildIn(
            root, B, VectorCollectionIndex.DEFAULT_RETAIN_GENERATIONS)) {
      // Never partial: not one of A's vectors survives into B's space.
      assertThat(rebuilt.size()).isZero();
      assertThat(rebuilt.contains(SCOPE, "a")).isFalse();
      assertThat(rebuilt.recipe()).contains(B);
      fill(rebuilt);
    }

    try (var reopened = VectorCollectionIndex.persistentIn(root, B)) {
      assertThat(reopened.size()).isEqualTo(2);
    }
    assertThatThrownBy(() -> VectorCollectionIndex.persistentIn(root, A))
        .isInstanceOf(EmbeddingSpaceMismatchException.class);
  }

  @Test
  @DisplayName("rebuild of a collection that predates recipes records the new one")
  void rebuildAttachesARecipeToALegacyCollection(@TempDir Path dir) {
    var root = dir.resolve("vectors");
    try (var legacy = VectorCollectionIndex.persistentIn(root, 3)) {
      fill(legacy);
    }

    try (var rebuilt =
        VectorCollectionIndex.rebuildIn(
            root, A, VectorCollectionIndex.DEFAULT_RETAIN_GENERATIONS)) {
      assertThat(rebuilt.size()).isZero();
      assertThat(rebuilt.recipe()).contains(A);
    }
    try (var reopened = VectorCollectionIndex.persistentIn(root, A)) {
      assertThat(reopened.recipe()).contains(A);
    }
  }

  @Test
  @DisplayName("rebuild of a fresh directory creates the collection, and it reopens before a write")
  void rebuildOfNothingCreates(@TempDir Path dir) {
    // The path the vectors trap bites: a collection built directly with a recipe anchors it in the
    // manifest at build, and closing before the first commit used to leave recipe.json missing.
    // Verified to fail with the sidecar pre-write in VectorCollectionIndex.adopt removed.
    var root = dir.resolve("vectors");
    try (var rebuilt =
        VectorCollectionIndex.rebuildIn(
            root, A, VectorCollectionIndex.DEFAULT_RETAIN_GENERATIONS)) {
      assertThat(rebuilt.recipe()).contains(A);
    }
    try (var reopened = VectorCollectionIndex.persistentIn(root, A)) {
      assertThat(reopened.size()).isZero();
    }
  }

  @Test
  @DisplayName("rebuild refuses a directory that does not hold a vectors collection")
  void rebuildRefusesAForeignDirectory(@TempDir Path dir) throws IOException {
    var root = dir.resolve("not-vectors");
    Files.createDirectories(root);
    Files.writeString(root.resolve("records.log"), "someone else's data");

    assertThatThrownBy(
            () ->
                VectorCollectionIndex.rebuildIn(
                    root, A, VectorCollectionIndex.DEFAULT_RETAIN_GENERATIONS))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("does not hold a vectors collection");
    assertThat(root.resolve("records.log")).exists();
  }

  @Test
  @DisplayName("an in-memory index records its recipe; one built without reports none")
  void inMemoryReportsItsRecipe() {
    try (var index = VectorCollectionIndex.inMemory(A)) {
      assertThat(index.recipe()).contains(A);
      assertThat(index.dimension()).isEqualTo(3);
      fill(index);
      assertThat(index.size()).isEqualTo(2);
    }
    try (var index = VectorCollectionIndex.inMemory(3)) {
      assertThat(index.recipe()).isEmpty();
      assertThat(index.embeddingSpace()).isEmpty();
    }
  }

  @Test
  @DisplayName("the recipe carries the identity's prefixes, so a prefix change is a new space")
  void prefixesArePartOfTheRecipe() {
    var plain = EmbeddingRecipes.of(EmbedderIdentity.ofCoordinate("g:a:1"), 3);
    var prefixed =
        EmbeddingRecipes.of(
            new EmbedderIdentity("g:a", "1", Optional.of("passage: "), Optional.of("query: ")), 3);

    assertThat(prefixed.documentPrefix()).contains("passage: ");
    assertThat(prefixed.queryPrefix()).contains("query: ");
    assertThat(prefixed.recipeHash()).isNotEqualTo(plain.recipeHash());
    assertThat(plain.metric()).isEqualTo(SimilarityFunction.COSINE);
    assertThat(plain.normalized()).isTrue();
    assertThat(plain.modelDigest()).isEmpty();
  }

  @Test
  @DisplayName("the recorded recipe, and so the dimension, is readable without opening (#199)")
  void recordedRecipeIsReadableWithoutOpening(@TempDir Path dir) {
    var root = dir.resolve("vectors");
    assertThat(VectorCollectionIndex.holdsCollection(root)).isFalse();
    assertThat(VectorCollectionIndex.recordedRecipe(root)).isEmpty();
    try (var index = VectorCollectionIndex.persistentIn(root, A)) {
      fill(index);
    }

    assertThat(VectorCollectionIndex.holdsCollection(root)).isTrue();
    assertThat(VectorCollectionIndex.recordedRecipe(root))
        .hasValueSatisfying(
            recipe -> {
              assertThat(recipe.recipeHash()).isEqualTo(A.recipeHash());
              assertThat(recipe.dimension()).isEqualTo(3);
            });
  }

  @Test
  @DisplayName("a collection without a recipe reports none, and still counts as a collection")
  void noRecipeReadsAsEmpty(@TempDir Path dir) {
    var root = dir.resolve("vectors");
    try (var index = VectorCollectionIndex.persistentIn(root, 3)) {
      fill(index);
    }
    assertThat(VectorCollectionIndex.holdsCollection(root)).isTrue();
    assertThat(VectorCollectionIndex.recordedRecipe(root)).isEmpty();
  }
}
