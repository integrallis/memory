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

import com.integrallis.vectors.core.EmbeddingRecipe;
import java.io.Serial;
import java.util.Optional;

/**
 * A collection was opened by an embedder whose recipe is not the one its vectors were made with.
 *
 * <p>Refused rather than tolerated because a mixed embedding space does not fail: queries embedded
 * by one model and scored against another's vectors return confidently ranked nonsense. Either side
 * may be absent — a collection that predates recipes records none, and an embedder that cannot name
 * its model requests none — and both of those are refusals too, because neither can prove the space
 * is one space.
 *
 * <p>The way forward is a full rebuild under the new recipe ({@link
 * VectorCollectionIndex#rebuildIn}), never a partial re-embed into the existing collection.
 */
public final class EmbeddingSpaceMismatchException extends IllegalStateException {

  @Serial private static final long serialVersionUID = 1L;

  /** Immutable records; transient only because the vectors type is not {@code Serializable}. */
  private final transient EmbeddingRecipe stored;

  private final transient EmbeddingRecipe requested;

  EmbeddingSpaceMismatchException(
      String message, EmbeddingRecipe stored, EmbeddingRecipe requested) {
    super(message);
    this.stored = stored;
    this.requested = requested;
  }

  /** The recipe the collection records, or empty when it records none. */
  public Optional<EmbeddingRecipe> stored() {
    return Optional.ofNullable(stored);
  }

  /** The recipe the opener asked for, or empty when its embedder declares no identity. */
  public Optional<EmbeddingRecipe> requested() {
    return Optional.ofNullable(requested);
  }
}
