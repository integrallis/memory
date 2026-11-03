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
package com.integrallis.memory.inference;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.inference.EmbedderIdentity;
import com.integrallis.models.api.EmbeddingBackend;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.modeljars.ModelJars;

/**
 * An {@link Embedder} backed by a model resolved from the classpath.
 *
 * <p>The model is a marker artifact: adding it as a dependency is what makes it available, and the
 * runtime verifies and loads the weights on first use. So embedding happens inside this process,
 * with no service to deploy, no key to hold, and no text leaving the machine — which is what allows
 * memory to be used where sending conversations to a third party is not permitted.
 *
 * <p>Loading a model is expensive and the handle is thread-safe, so build one of these per model
 * and share it. It owns native resources: {@link #close()} releases them.
 */
public final class ModelJarsEmbedder implements Embedder, AutoCloseable {

  private final EmbeddingBackend backend;
  private final String modelId;

  /**
   * Opens the embedding model identified by {@code coordinate}, for example {@code
   * org.modeljars.huggingface:second-state.all-minilm-l6-v2-embedding-gguf.q4_k_m:2.0.0-q4_k_m.2}.
   *
   * @throws IllegalStateException if the model cannot be resolved or loaded
   */
  public static ModelJarsEmbedder open(String coordinate) {
    Objects.requireNonNull(coordinate, "coordinate");
    try {
      return new ModelJarsEmbedder(ModelJars.openEmbedding(coordinate), coordinate);
    } catch (RuntimeException e) {
      throw new IllegalStateException("cannot open embedding model " + coordinate, e);
    }
  }

  /** Wraps an already-opened backend, so a caller managing model lifecycles can supply its own. */
  public ModelJarsEmbedder(EmbeddingBackend backend, String modelId) {
    this.backend = Objects.requireNonNull(backend, "backend");
    this.modelId = Objects.requireNonNull(modelId, "modelId");
  }

  /** Which model produced these vectors — needed to tell whose embeddings an index holds. */
  public String modelId() {
    return modelId;
  }

  /**
   * The model's coordinate as an identity, with no prefixes because this embedder applies none.
   * Empty when the id this was built with is not a {@code group:artifact:version} coordinate, so a
   * caller-supplied label is never passed off as a versioned model.
   */
  @Override
  public Optional<EmbedderIdentity> identity() {
    try {
      return Optional.of(EmbedderIdentity.ofCoordinate(modelId));
    } catch (IllegalArgumentException notACoordinate) {
      return Optional.empty();
    }
  }

  @Override
  public float[] embed(String text) {
    return backend.embed(Objects.requireNonNull(text, "text"));
  }

  @Override
  public List<float[]> embedAll(List<String> texts) {
    Objects.requireNonNull(texts, "texts");
    if (texts.isEmpty()) {
      return List.of();
    }
    // Batched: the model's fixed cost is paid once rather than per memory, which is what makes
    // re-embedding a whole store during consolidation affordable.
    return List.copyOf(backend.embedAllAsList(texts));
  }

  @Override
  public int dimension() {
    return backend.dimension();
  }

  @Override
  public void close() {
    backend.close();
  }
}
