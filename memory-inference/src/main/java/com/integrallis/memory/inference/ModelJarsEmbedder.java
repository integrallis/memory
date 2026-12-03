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
import com.integrallis.memory.api.inference.InferenceFailedException;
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
 * <p><b>Concurrency</b> (#466). The model underneath is not thread-safe: ModelJars returns the
 * pure-Java {@code GgufEmbeddingBackend}, documented "Not thread-safe: each call drives one
 * sequence through shared backend state and resets it between texts. Use one instance per thread,
 * or guard it" (models 0.5.22), and the rotary position table it shares keeps per-call prepared
 * state. Concurrent calls into one instance were measured to fail ("batchIndex out of range",
 * "softmax input contains NaN") on EmbeddingGemma. So this class guards it: every call into the
 * model holds one lock, and concurrent callers of one instance queue. It is therefore safe to
 * share, but one instance embeds one text at a time; for throughput, {@link PooledEmbedder} opens
 * several instances, each of which serialises in turn. Loading a model is expensive, so build one
 * of these per model (or a pool) and share it. It owns native resources: {@link #close()} releases
 * them.
 */
public final class ModelJarsEmbedder implements Embedder, AutoCloseable {

  private final EmbeddingBackend backend;
  private final String modelId;

  /** Held for every call into {@link #backend}, which is not safe for concurrent use. */
  private final java.util.concurrent.locks.ReentrantLock model =
      new java.util.concurrent.locks.ReentrantLock();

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
    Objects.requireNonNull(text, "text");
    model.lock();
    try {
      return backend.embed(text);
    } catch (RuntimeException failed) {
      throw asInferenceFailure(failed);
    } finally {
      model.unlock();
    }
  }

  @Override
  public List<float[]> embedAll(List<String> texts) {
    Objects.requireNonNull(texts, "texts");
    if (texts.isEmpty()) {
      return List.of();
    }
    // Batched: the model's fixed cost is paid once rather than per memory, which is what makes
    // re-embedding a whole store during consolidation affordable.
    model.lock();
    try {
      return List.copyOf(backend.embedAllAsList(texts));
    } catch (RuntimeException failed) {
      throw asInferenceFailure(failed);
    } finally {
      model.unlock();
    }
  }

  /**
   * The refusals the pure-Java backends (models 0.5.22) give an input longer than the model's
   * window: "... tokens exceeds the model's context length of N" (BERT, the llama encoder, LFM2)
   * and "sequence length must be in [1, N]" (EmbeddingGemma 2). models has no typed exception for
   * this yet; until it does, both messages are recognised here.
   */
  private static final java.util.regex.Pattern TOO_LONG =
      java.util.regex.Pattern.compile("context length|^sequence length must be in \\[1, [0-9]+\\]");

  static boolean inputTooLong(String message) {
    return message != null && TOO_LONG.matcher(message).find();
  }

  /**
   * The model's failure as an {@link InferenceFailedException}, so a server answers 503 rather than
   * 400 (review of #477). An input longer than the model's context stays an {@link
   * IllegalArgumentException}: that is the caller's input, and consolidation compresses a summary
   * that outgrew the window on exactly that exception.
   */
  private RuntimeException asInferenceFailure(RuntimeException failed) {
    if (failed instanceof IllegalArgumentException && inputTooLong(failed.getMessage())) {
      return failed;
    }
    if (failed instanceof InferenceFailedException) {
      return failed;
    }
    return new InferenceFailedException(
        "embedding model " + modelId + " failed: " + failed.getMessage(), failed);
  }

  @Override
  public int dimension() {
    return backend.dimension();
  }

  @Override
  public void close() {
    model.lock();
    try {
      backend.close();
    } finally {
      model.unlock();
    }
  }
}
