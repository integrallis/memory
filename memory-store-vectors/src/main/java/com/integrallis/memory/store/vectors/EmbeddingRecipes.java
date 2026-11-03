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

import com.integrallis.memory.api.inference.EmbedderIdentity;
import com.integrallis.vectors.core.EmbeddingRecipe;
import com.integrallis.vectors.core.SimilarityFunction;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Translates memory's vendor-neutral {@link EmbedderIdentity} into the vectors library's {@link
 * EmbeddingRecipe}, the identity a collection records and checks at open.
 *
 * <p><b>What the recipe says, and what it does not.</b> The model, its version and the two prefixes
 * come from the embedder. The metric is cosine and {@code normalized} is true because {@link
 * VectorCollectionIndex} normalises every vector on write and builds a cosine collection; vectors
 * cross-checks the recipe's dimension and metric against the collection's and refuses a
 * disagreement.
 *
 * <p>Pooling, the input-token limit and the truncation rule are <em>not</em> known to memory: the
 * model runtime pools, and memory's long-text policy splits over-long input before it reaches the
 * model. Those three take the values vectors' own {@code EmbeddingRecipe.declared} uses ({@code
 * Pooling.NONE}, {@code 8192}, {@code Truncation.REJECT}) so that the recipe hash depends only on
 * what memory actually knows. They are constants of this translation, not claims about the model.
 *
 * <p>No weights digest is recorded, so every recipe made here is {@code DECLARED}: a silent swap of
 * the weights behind the same coordinate would not be detected. A ModelJars marker version pins its
 * weights by construction, but that is still a statement rather than a check.
 */
public final class EmbeddingRecipes {

  /** The values {@code EmbeddingRecipe.declared} uses; see the class comment for why. */
  private static final int MAX_INPUT_TOKENS = 8192;

  private EmbeddingRecipes() {}

  /** The recipe for vectors of {@code dimension} produced by the embedder {@code identity}. */
  public static EmbeddingRecipe of(EmbedderIdentity identity, int dimension) {
    Objects.requireNonNull(identity, "identity");
    return new EmbeddingRecipe(
        identity.model(),
        identity.version(),
        Optional.empty(),
        dimension,
        SimilarityFunction.COSINE,
        true,
        EmbeddingRecipe.Pooling.NONE,
        identity.documentPrefix(),
        identity.queryPrefix(),
        MAX_INPUT_TOKENS,
        EmbeddingRecipe.Truncation.REJECT,
        Map.of());
  }

  /** One line naming a recipe, for refusal messages and logs: model, version and hash. */
  static String describe(EmbeddingRecipe recipe) {
    return recipe.modelId() + ' ' + recipe.modelVersion() + " (recipe " + recipe.recipeHash() + ')';
  }
}
