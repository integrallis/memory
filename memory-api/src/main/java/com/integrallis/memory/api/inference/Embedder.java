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
package com.integrallis.memory.api.inference;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Turns memory text into the vectors a semantic index stores.
 *
 * <p>The whole interface is one method so that a local model, a hosted API, or a fixed test double
 * are interchangeable without the engine knowing which it has. Nothing above this interface should
 * be able to tell whether inference left the process — that is what makes running entirely
 * in-process a deployment choice rather than an architectural one.
 *
 * <p>Implementations must be deterministic for a given model and input: the same text embedded
 * twice has to produce the same vector, or a memory would drift out from under its own index. They
 * must also be safe to call from several threads.
 */
@FunctionalInterface
public interface Embedder {

  /** The vector for {@code text}, of length {@link #dimension()}. */
  float[] embed(String text);

  /**
   * Vectors for several texts, in the order given.
   *
   * <p>Overriding this is usually worthwhile: a model that batches amortises its fixed cost across
   * the inputs, which matters when a consolidation pass re-embeds thousands of memories at once.
   */
  default List<float[]> embedAll(List<String> texts) {
    Objects.requireNonNull(texts, "texts");
    var vectors = new ArrayList<float[]>(texts.size());
    for (var text : texts) {
      vectors.add(embed(text));
    }
    return List.copyOf(vectors);
  }

  /**
   * The length of every vector this embedder produces, which the index is built to match.
   *
   * <p>Derived from a probe by default so a lambda can implement the interface; an implementation
   * that knows its dimension should say so rather than embedding a throwaway string.
   */
  default int dimension() {
    return embed("").length;
  }

  /**
   * Which model produced these vectors, when the embedder can say.
   *
   * <p>An index bound to an identity refuses to be opened by an embedder with a different one,
   * because two models' vectors share a dimension without sharing a space. Empty by default so that
   * a lambda or a test double still implements the interface; such an embedder can fill an index
   * that records no identity, and is refused by one that does.
   */
  default Optional<EmbedderIdentity> identity() {
    return Optional.empty();
  }
}
