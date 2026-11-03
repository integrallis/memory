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
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;

/**
 * An {@link Embedder} that multiplexes concurrent callers over a pool of model instances.
 *
 * <p>One in-process model saturates only a few cores (its internal parallelism tops out around
 * three), so a server handling concurrent requests through a single instance leaves most of the
 * machine idle — measured first in the benchmark harness, whose sweep runs open one instance per
 * few cores for exactly this reason. Each {@link #embed} borrows an instance for the duration of
 * one call and blocks when all are busy, which is the correct backpressure: callers queue at the
 * cost of latency, never at the cost of a corrupted model.
 *
 * <p>Instances of one coordinate produce bit-identical vectors (measured, 57k texts across
 * machines), so pooling does not perturb what an index stores.
 */
public final class PooledEmbedder implements Embedder, AutoCloseable {

  private final List<ModelJarsEmbedder> workers;
  private final BlockingQueue<ModelJarsEmbedder> available;
  private final int dimension;

  private PooledEmbedder(List<ModelJarsEmbedder> workers) {
    this.workers = workers;
    this.available = new ArrayBlockingQueue<>(workers.size(), true, workers);
    this.dimension = workers.getFirst().dimension();
  }

  /**
   * Opens {@code workers} instances of the model, or as many as memory allows: if some open and a
   * later one fails, the pool runs with what it has rather than refusing to start; if none open,
   * the failure surfaces.
   */
  public static PooledEmbedder open(String coordinate, int workers) {
    if (workers < 1) {
      throw new IllegalArgumentException("workers must be at least 1, got " + workers);
    }
    var opened = new ArrayList<ModelJarsEmbedder>(workers);
    try {
      for (var i = 0; i < workers; i++) {
        opened.add(ModelJarsEmbedder.open(coordinate));
      }
    } catch (RuntimeException e) {
      if (opened.isEmpty()) {
        throw e;
      }
    }
    return new PooledEmbedder(List.copyOf(opened));
  }

  /** How many model instances actually opened. */
  public int workers() {
    return workers.size();
  }

  @Override
  public int dimension() {
    return dimension;
  }

  /** Every worker opened the same coordinate, so the first one speaks for the pool. */
  @Override
  public Optional<EmbedderIdentity> identity() {
    return workers.getFirst().identity();
  }

  @Override
  public float[] embed(String text) {
    ModelJarsEmbedder worker;
    try {
      worker = available.take();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("interrupted waiting for an embedder", e);
    }
    try {
      return worker.embed(text);
    } finally {
      available.add(worker);
    }
  }

  @Override
  public void close() {
    workers.forEach(ModelJarsEmbedder::close);
  }
}
