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

import com.integrallis.vectors.core.EmbeddingRecipe;
import com.integrallis.vectors.core.SimilarityFunction;
import com.integrallis.vectors.db.VectorCollection;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Characterises the vectors behaviour {@link VectorCollectionIndex} works around, so the workaround
 * is retired by evidence rather than by memory.
 *
 * <p>A persistent collection built with a recipe anchors the recipe's hash in its manifest at build
 * time, but writes {@code recipe.json} only on a commit that has work. Closed (or killed) before
 * that first commit, it leaves a manifest that anchors a file that does not exist, and every later
 * open fails. If this test starts failing, vectors has fixed the ordering and the sidecar pre-write
 * in {@link VectorCollectionIndex} can be reconsidered.
 */
class RecipeAnchorTrapTest {

  private static final EmbeddingRecipe RECIPE =
      EmbeddingRecipe.declared("org.example:model-a", "1", 3, SimilarityFunction.COSINE);

  private static VectorCollection open(Path root) {
    return VectorCollection.builder()
        .dimension(3)
        .metric(SimilarityFunction.COSINE)
        .storagePath(root)
        .embeddingRecipe(RECIPE)
        .build();
  }

  @Test
  @DisplayName("vectors alone: a recipe collection closed before its first commit does not reopen")
  void upstreamTrapStillPresent(@TempDir Path dir) {
    var root = dir.resolve("vectors");
    open(root).close();

    assertThat(Files.exists(root.resolve("recipe.json"))).isFalse();
    assertThatThrownBy(() -> open(root))
        .isInstanceOf(UncheckedIOException.class)
        .hasRootCauseMessage(
            "Collection manifest declares an embedding recipe (hash "
                + RECIPE.recipeHash()
                + ") but recipe.json is missing. The collection claims provenance it cannot"
                + " produce; restore the file or rebuild the collection.");
  }
}
