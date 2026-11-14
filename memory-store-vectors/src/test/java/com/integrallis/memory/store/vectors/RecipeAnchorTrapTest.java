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
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Characterises the vectors behaviour {@link VectorCollectionIndex} works around, so the workaround
 * is retired by evidence rather than by memory.
 *
 * <p>History. Through vectors 0.1.33 a persistent collection built with a recipe anchored the
 * recipe's hash in its manifest at build time but wrote {@code recipe.json} only on a commit that
 * had work; closed before that first commit, it never reopened. vectors 0.1.34 writes the sidecar
 * at build time, which closes that trap — but writes it before anything has created the storage
 * root, so building at a path that does not exist yet fails instead (fixed in vectors 0.1.36). This
 * test pins both facts for the version this build resolves (0.1.34 through modeljars 0.1.78). When
 * the second one starts failing, the pin has moved past 0.1.36 and the sidecar pre-write in {@link
 * VectorCollectionIndex} can be reconsidered.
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
  @DisplayName("vectors 0.1.34: a recipe collection closed before its first commit reopens")
  void emptyRecipeCollectionReopens(@TempDir Path dir) throws IOException {
    var root = dir.resolve("vectors");
    Files.createDirectories(root);
    open(root).close();

    assertThat(Files.exists(root.resolve("recipe.json"))).isTrue();
    try (var reopened = open(root)) {
      assertThat(reopened).isNotNull();
    }
  }

  @Test
  @DisplayName(
      "vectors 0.1.34: building a recipe collection at a path that does not exist yet fails")
  void freshStoragePathStillFails(@TempDir Path dir) {
    var root = dir.resolve("vectors");

    assertThatThrownBy(() -> open(root))
        .isInstanceOf(UncheckedIOException.class)
        .hasMessage("failed to write recipe.json")
        .rootCause()
        .isInstanceOf(NoSuchFileException.class);
  }
}
