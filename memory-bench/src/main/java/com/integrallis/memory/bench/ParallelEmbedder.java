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

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.inference.ModelJarsEmbedder;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Runs several copies of an embedding model at once so a sweep uses the machine it is given.
 *
 * <p>Measured on a twelve-core machine, a single model held about 2.8 cores busy: it parallelises
 * internally but not enough to fill the box, and the remaining three quarters sat idle while a
 * dataset took twenty minutes to encode. That matters beyond impatience — a benchmark host is
 * chosen for its core count, and hardware the harness cannot use is hardware paid for and wasted.
 *
 * <p>Each worker owns its own model instance rather than sharing one. The backend makes no
 * documented thread-safety promise, and a benchmark that produced subtly wrong vectors under
 * concurrency would be far worse than a slow one. The cost is one model resident per worker, which
 * for a small embedding model is tens of megabytes.
 *
 * <p>Platform threads, not virtual ones: this is CPU-bound native work with no blocking to yield
 * on, so more threads than cores would only add contention.
 */
final class ParallelEmbedder implements Embedder, AutoCloseable {

  private final List<ModelJarsEmbedder> workers;
  private final ExecutorService executor;

  private ParallelEmbedder(List<ModelJarsEmbedder> workers, ExecutorService executor) {
    this.workers = workers;
    this.executor = executor;
  }

  /**
   * Opens {@code workers} copies of a model, or as many as can be opened.
   *
   * <p>Falls back to however many succeeded, because a sweep that runs slowly is worth more than
   * one that will not start; if none open, the failure is raised rather than hidden.
   */
  static ParallelEmbedder open(String coordinate, int workers) {
    var opened = new ArrayList<ModelJarsEmbedder>(workers);
    try {
      for (var i = 0; i < workers; i++) {
        opened.add(ModelJarsEmbedder.open(coordinate));
      }
    } catch (RuntimeException e) {
      if (opened.isEmpty()) {
        throw e;
      }
      System.out.printf(
          "Opened %d of %d model instances (%s); continuing with fewer.%n",
          opened.size(), workers, e.getMessage());
    }
    return new ParallelEmbedder(List.copyOf(opened), Executors.newFixedThreadPool(opened.size()));
  }

  /** How many models are actually resident, which may be fewer than requested. */
  int workerCount() {
    return workers.size();
  }

  @Override
  public int dimension() {
    return workers.getFirst().dimension();
  }

  @Override
  public float[] embed(String text) {
    return workers.getFirst().embed(text);
  }

  @Override
  public List<float[]> embedAll(List<String> texts) {
    if (workers.size() == 1 || texts.size() < workers.size()) {
      return workers.getFirst().embedAll(texts);
    }
    // Contiguous blocks, one per worker, reassembled in the original order. Order is part of the
    // contract: callers pair these vectors with their texts positionally.
    var vectors = new float[texts.size()][];
    var futures = new ArrayList<Future<?>>(workers.size());
    var blockSize = (texts.size() + workers.size() - 1) / workers.size();
    for (var w = 0; w < workers.size(); w++) {
      var worker = workers.get(w);
      var from = w * blockSize;
      var to = Math.min(texts.size(), from + blockSize);
      if (from >= to) {
        break;
      }
      futures.add(
          executor.submit(
              () -> {
                var block = worker.embedAll(texts.subList(from, to));
                for (var i = 0; i < block.size(); i++) {
                  vectors[from + i] = block.get(i);
                }
              }));
    }
    for (var future : futures) {
      try {
        future.get();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException("interrupted while embedding", e);
      } catch (java.util.concurrent.ExecutionException e) {
        throw new IllegalStateException("embedding failed", e.getCause());
      }
    }
    return List.of(vectors);
  }

  @Override
  public void close() {
    executor.shutdownNow();
    workers.forEach(ModelJarsEmbedder::close);
  }
}
