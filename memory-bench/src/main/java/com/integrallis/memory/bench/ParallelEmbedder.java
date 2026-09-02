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
  private final java.util.concurrent.atomic.AtomicInteger truncated =
      new java.util.concurrent.atomic.AtomicInteger();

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

  /**
   * How many texts had to be shortened to fit the model's context window.
   *
   * <p>Reported with the results rather than swallowed: a truncated passage may have lost the very
   * sentence that answered the query, which caps recall for reasons that have nothing to do with
   * retrieval quality.
   */
  int truncatedCount() {
    return truncated.get();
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
      // Still through the truncation guard: this shortcut once went to the raw backend, so a
      // single over-long text in a batch smaller than the worker count — the final batch of a
      // sweep, typically — threw and abandoned the run that every earlier batch had survived.
      var result = new ArrayList<float[]>(texts.size());
      for (var text : texts) {
        result.add(embedWithinContext(workers.getFirst(), text));
      }
      return List.copyOf(result);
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
                for (var i = from; i < to; i++) {
                  vectors[i] = embedWithinContext(worker, texts.get(i));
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

  /**
   * Embeds one text, shortening it if the model refuses its length.
   *
   * <p>All-MiniLM accepts 512 tokens; HotpotQA and 2WikiMultihopQA carry passages well past that,
   * and an exception mid-sweep abandons the whole dataset. There is no way to ask the backend how
   * many tokens a string will become, so the text is cut back progressively rather than guessed at
   * from a characters-per-token ratio, which keeps as much of each passage as the model will take.
   */
  private float[] embedWithinContext(ModelJarsEmbedder worker, String text) {
    var candidate = text;
    var first = true;
    while (true) {
      try {
        return worker.embed(candidate);
      } catch (IllegalArgumentException e) {
        if (!String.valueOf(e.getMessage()).contains("context length") || candidate.length() < 32) {
          throw e;
        }
        if (first) {
          truncated.incrementAndGet();
          // Long inputs converge slowly by proportion alone: a conversational session runs to
          // several times the window, and shaving 15% at a time takes many passes through the
          // model. Drop straight to a length that comfortably fits, then ease down from there.
          candidate = cutToWordBoundary(candidate, Math.min(candidate.length() - 1, 1800));
          first = false;
        } else {
          candidate = cutToWordBoundary(candidate, (int) (candidate.length() * 0.85));
        }
      }
    }
  }

  private static String cutToWordBoundary(String text, int limit) {
    var cut = Math.min(limit, text.length());
    var space = text.lastIndexOf(' ', cut);
    return text.substring(0, space > limit / 2 ? space : cut);
  }

  @Override
  public void close() {
    executor.shutdownNow();
    workers.forEach(ModelJarsEmbedder::close);
  }
}
