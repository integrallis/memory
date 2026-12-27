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

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.abort;

import com.integrallis.memory.api.inference.Embedder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.IntFunction;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.modeljars.ModelJar;
import org.modeljars.ModelJars;
import org.modeljars.ModelLoadOptions;

/**
 * #466: one model instance shared by concurrent callers, as the server's pool of one shared it.
 *
 * <p>The model underneath is not thread-safe ({@code GgufEmbeddingBackend}, models 0.5.22: "Not
 * thread-safe: each call drives one sequence through shared backend state ... Use one instance per
 * thread, or guard it"), and the server handed a bare instance to concurrent writes whenever its
 * pool resolved to one. The race showed as a 400 "batchIndex out of range"; a race that does not
 * throw would store a wrong vector and say nothing. So every concurrent vector here is compared
 * with the one the same text gets alone, bit for bit, not within a tolerance.
 *
 * <p>Two real models: the smallest qualified one (MiniLM, an encoder with learned positions), and
 * the server's default (EmbeddingGemma, whose rotary position state is what the CI failure raced
 * on). Opened offline unless {@code MEMORY_FETCH_TEST_WEIGHTS=true}, which CI's build job sets
 * beside a weights cache; locally, a build without the weights cached skips the case. Scenario 38
 * drives the same path end to end.
 */
class ConcurrentEmbeddingTest {

  static final String MINILM =
      "org.modeljars.huggingface:second-state.all-minilm-l6-v2-embedding-gguf.q4_k_m:2.0.0-q4_k_m.2";
  static final String GEMMA =
      "org.modeljars.huggingface:ggml-org.embeddinggemma-300m-gguf.q8_0:3.0.0-q8_0.1";

  /** Lengths differ on purpose: per-call state sized to one text is wrong for the next. */
  private static final List<String> TEXTS = texts();

  private static final int ROUNDS = 3;

  private static final Map<String, ModelJarsEmbedder> OPEN = new HashMap<>();
  private static final Map<String, List<float[]>> SEQUENTIAL = new HashMap<>();

  @AfterAll
  static void closeModels() {
    OPEN.values().forEach(ModelJarsEmbedder::close);
  }

  /**
   * Whether the weights may be downloaded: CI's build job sets {@code
   * MEMORY_FETCH_TEST_WEIGHTS=true} beside a model-weights cache, so these cases run there rather
   * than skip. Locally, absent weights skip the case and nothing is downloaded.
   */
  private static boolean fetchWeights() {
    return "true".equals(System.getenv("MEMORY_FETCH_TEST_WEIGHTS"));
  }

  private static ModelJarsEmbedder shared(String coordinate) {
    var embedder =
        OPEN.computeIfAbsent(
            coordinate,
            c -> {
              try {
                return new ModelJarsEmbedder(
                    ModelJars.openEmbedding(
                        ModelJar.of(c),
                        ModelLoadOptions.builder().offline(!fetchWeights()).build()),
                    c);
              } catch (RuntimeException | LinkageError e) {
                if (System.getenv("CI") != null || fetchWeights()) {
                  throw new IllegalStateException(
                      "required concurrent embedding fixture could not load: " + c, e);
                }
                abort("offline embedding fixture unavailable: " + c + ": " + e);
                return null;
              }
            });
    SEQUENTIAL.computeIfAbsent(coordinate, c -> TEXTS.stream().map(embedder::embed).toList());
    return embedder;
  }

  private static List<String> texts() {
    var out = new ArrayList<String>();
    for (var i = 0; i < 24; i++) {
      out.add(
          "Message "
              + i
              + ": "
              + "the ledger item was reconciled after the night batch finished. "
                  .repeat(1 + i % 5));
    }
    return List.copyOf(out);
  }

  @ParameterizedTest
  @ValueSource(strings = {MINILM, GEMMA})
  void concurrentEmbedsOnOneInstanceEqualTheSequentialOnesBitForBit(String coordinate) {
    assertEqualToSequential(shared(coordinate), SEQUENTIAL.get(coordinate));
  }

  @ParameterizedTest
  @ValueSource(strings = {MINILM, GEMMA})
  void concurrentBatchesOnOneInstanceEqualTheSequentialOnesBitForBit(String coordinate) {
    var embedder = shared(coordinate);
    var sequential = SEQUENTIAL.get(coordinate);
    var half = TEXTS.size() / 2;
    var halves = List.of(TEXTS.subList(0, half), TEXTS.subList(half, TEXTS.size()));
    var failures = new ArrayList<String>();
    for (var round = 0; round < ROUNDS; round++) {
      var results = new AtomicReferenceArray<Object>(8);
      runTogether(results.length(), n -> embedder.embedAll(halves.get(n % 2)), results);
      for (var n = 0; n < results.length(); n++) {
        var offset = (n % 2) * half;
        if (results.get(n) instanceof List<?> vectors) {
          for (var i = 0; i < vectors.size(); i++) {
            if (!sameBits((float[]) vectors.get(i), sequential.get(offset + i))) {
              failures.add("round " + round + " batch " + n + " text " + (offset + i) + " differs");
            }
          }
        } else {
          failures.add("round " + round + " batch " + n + " threw " + results.get(n));
        }
      }
    }
    assertThat(failures).as("concurrent batches on one instance").isEmpty();
  }

  @ParameterizedTest
  @ValueSource(strings = {MINILM, GEMMA})
  void aPoolOfOneEqualsTheSequentialVectorsBitForBit(String coordinate) {
    shared(coordinate); // the sequential vectors, and the skip when the weights are absent
    try (var pool = PooledEmbedder.open(coordinate, 1)) {
      assertEqualToSequential(pool, SEQUENTIAL.get(coordinate));
    }
  }

  private static void assertEqualToSequential(Embedder embedder, List<float[]> sequential) {
    var failures = new ArrayList<String>();
    for (var round = 0; round < ROUNDS; round++) {
      var results = new AtomicReferenceArray<Object>(TEXTS.size());
      runTogether(TEXTS.size(), n -> embedder.embed(TEXTS.get(n)), results);
      for (var n = 0; n < TEXTS.size(); n++) {
        var result = results.get(n);
        if (!(result instanceof float[] vector)) {
          failures.add("round " + round + " text " + n + " threw " + result);
        } else if (!sameBits(vector, sequential.get(n))) {
          failures.add("round " + round + " text " + n + " differs from its sequential vector");
        }
      }
    }
    assertThat(failures).as("concurrent embeds on one instance").isEmpty();
  }

  /** Runs {@code count} calls on their own threads, released together; keeps result or error. */
  private static void runTogether(
      int count, IntFunction<Object> call, AtomicReferenceArray<Object> out) {
    var gate = new CountDownLatch(1);
    var threads = new ArrayList<Thread>(count);
    for (var n = 0; n < count; n++) {
      var index = n;
      threads.add(
          Thread.ofPlatform()
              .start(
                  () -> {
                    try {
                      gate.await();
                      out.set(index, call.apply(index));
                    } catch (InterruptedException e) {
                      Thread.currentThread().interrupt();
                      out.set(index, e);
                    } catch (RuntimeException | Error e) {
                      out.set(index, e);
                    }
                  }));
    }
    gate.countDown();
    for (var thread : threads) {
      try {
        thread.join();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new AssertionError("interrupted", e);
      }
    }
  }

  private static boolean sameBits(float[] a, float[] b) {
    if (a.length != b.length) {
      return false;
    }
    for (var i = 0; i < a.length; i++) {
      if (Float.floatToRawIntBits(a[i]) != Float.floatToRawIntBits(b[i])) {
        return false;
      }
    }
    return true;
  }
}
