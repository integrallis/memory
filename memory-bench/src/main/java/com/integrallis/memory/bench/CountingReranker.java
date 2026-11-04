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
package com.integrallis.memory.bench;

import com.integrallis.memory.api.inference.Reranker;
import java.time.Duration;
import java.util.List;
import java.util.Objects;

/**
 * A reranker that counts the calls it answers, so a rerank arm can prove from the stage itself that
 * the stage ran (working agreement, "verify effects, never declarations": an arm once compared a
 * baseline against itself because the configured reranker was never in the jar).
 *
 * <p>Also accumulates the wall time spent inside the delegate. That is recorded for planning only;
 * it is laptop time, not a benchmark.
 */
final class CountingReranker implements Reranker {

  private final String id;
  private final Reranker delegate;
  private long calls;
  private long documents;
  private long nanos;
  private java.io.BufferedWriter pairs;
  private String label = "";
  private static final com.fasterxml.jackson.databind.ObjectMapper JSON =
      new com.fasterxml.jackson.databind.ObjectMapper();

  CountingReranker(String id, Reranker delegate) {
    this.id = Objects.requireNonNull(id, "id");
    this.delegate = Objects.requireNonNull(delegate, "delegate");
  }

  /** What answers, as resolved — the coordinate, not the short name asked for. */
  String id() {
    return id;
  }

  synchronized long calls() {
    return calls;
  }

  /** Candidate documents scored across all calls. */
  synchronized long documents() {
    return documents;
  }

  /** Wall time inside the delegate across all calls. */
  synchronized Duration time() {
    return Duration.ofNanos(nanos);
  }

  /**
   * Also writes every (query, candidate) pair the stage is handed to {@code file}, one JSON object
   * per line with the current {@linkplain #label label}, so the pairs can be tokenized afterwards
   * by the model's own tokenizer ({@link RerankWindowProbe}).
   */
  synchronized void recordPairs(java.nio.file.Path file) {
    try {
      java.nio.file.Files.createDirectories(file.toAbsolutePath().getParent());
      pairs = java.nio.file.Files.newBufferedWriter(file);
    } catch (java.io.IOException e) {
      throw new java.io.UncheckedIOException("cannot record rerank pairs to " + file, e);
    }
  }

  /** Names the configuration the next calls belong to, for the recorded pairs. */
  synchronized void label(String configuration) {
    this.label = Objects.requireNonNull(configuration, "configuration");
  }

  /** Flushes and closes the pair record, if one is being written. */
  synchronized void closePairs() {
    if (pairs != null) {
      try {
        pairs.close();
      } catch (java.io.IOException e) {
        throw new java.io.UncheckedIOException("cannot close the rerank pair record", e);
      }
      pairs = null;
    }
  }

  @Override
  public synchronized List<Integer> rerank(String query, List<String> candidates) {
    if (pairs != null) {
      try {
        for (var candidate : candidates) {
          pairs.write(
              JSON.writeValueAsString(
                  java.util.Map.of("configuration", label, "query", query, "document", candidate)));
          pairs.newLine();
        }
      } catch (java.io.IOException e) {
        throw new java.io.UncheckedIOException("cannot record rerank pairs", e);
      }
    }
    var started = System.nanoTime();
    var order = delegate.rerank(query, candidates);
    nanos += System.nanoTime() - started;
    calls++;
    documents += candidates.size();
    return order;
  }
}
