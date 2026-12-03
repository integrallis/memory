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

import com.integrallis.memory.api.inference.Reranker;
import com.integrallis.models.api.RerankingModel;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.stream.IntStream;
import org.modeljars.ModelJarRerankingRuntime;
import org.modeljars.ModelJars;

/**
 * A local cross-encoder reranker from ModelJars (#134): scores each candidate against the query and
 * orders by score, highest first, ties kept in their input order so a rerank never shuffles what it
 * cannot tell apart.
 */
public final class LocalReranker implements Reranker, AutoCloseable {

  private final String coordinate;
  private final ModelJarRerankingRuntime runtime;
  private final RerankingModel model;

  private LocalReranker(String coordinate, ModelJarRerankingRuntime runtime) {
    this.coordinate = coordinate;
    this.runtime = runtime;
    this.model = runtime.model();
  }

  /** Opens {@code modeljars:<marker coordinate>} or the bare coordinate. */
  public static LocalReranker open(String configured) {
    Objects.requireNonNull(configured, "configured");
    var coordinate =
        configured.startsWith(LocalChatModel.PREFIX)
            ? configured.substring(LocalChatModel.PREFIX.length())
            : configured;
    return new LocalReranker(coordinate, ModelJars.openRerankingRuntime(coordinate));
  }

  /** Orders indexes by descending score, input order breaking ties. */
  static List<Integer> order(List<Double> scores) {
    var indexes = new ArrayList<>(IntStream.range(0, scores.size()).boxed().toList());
    indexes.sort(Comparator.comparing((Integer i) -> scores.get(i)).reversed());
    return List.copyOf(indexes);
  }

  /** What answers: {@code modeljars:<coordinate>}. */
  public String id() {
    return LocalChatModel.PREFIX + coordinate;
  }

  /**
   * {@code modeljars/<backend>}, read from the reranking qualification ModelJars selected the
   * runtime by.
   */
  public String route() {
    return "modeljars/" + runtime.qualification().backend();
  }

  @Override
  public List<Integer> rerank(String query, List<String> documents) {
    if (documents.isEmpty()) {
      return List.of();
    }
    synchronized (this) {
      try {
        return order(model.scoreAll(query, documents));
      } catch (RuntimeException failed) {
        // The model failing is not the caller's error: a server answers 503 (review of #477).
        throw new com.integrallis.memory.api.inference.InferenceFailedException(
            "reranking model " + coordinate + " failed: " + failed.getMessage(), failed);
      }
    }
  }

  @Override
  public void close() {
    runtime.close();
  }
}
