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

import com.integrallis.memory.inference.ModelJarsEmbedder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

/**
 * On-demand embedding latency probe — a diagnostic, not an assertion, so it only runs when asked
 * ({@code -Dmemory.bench.embedProbe=<model>}). Exists because the REST server measured ~0.6s/token
 * on one workstation (register row 5l) and the question "is that the machine or the server path?"
 * must be answered by measurement through the exact embedder the benchmarks use.
 */
class EmbedSpeedProbeTest {

  @Test
  @EnabledIfSystemProperty(named = "memory.bench.embedProbe", matches = ".+")
  void timeSingleEmbedsBySize() {
    var key = System.getProperty("memory.bench.embedProbe");
    var coordinate =
        switch (key) {
          case "minilm" ->
              "org.modeljars.huggingface:second-state.all-minilm-l6-v2-embedding-gguf.q4_k_m:2.0.0-q4_k_m.1";
          case "gemma" ->
              "org.modeljars.huggingface:ggml-org.embeddinggemma-300m-gguf.q8_0:3.0.0-q8_0.1";
          default -> key;
        };
    try (var embedder = ModelJarsEmbedder.open(coordinate)) {
      // warm-up
      embedder.embed("warm up the pipeline");
      for (var words : new int[] {50, 300, 900}) {
        var text = "alpha beta gamma delta epsilon zeta eta theta ".repeat(words / 8);
        var t0 = System.nanoTime();
        embedder.embed(text);
        var seconds = (System.nanoTime() - t0) / 1e9;
        System.out.printf(
            "embedProbe %s: %d words -> %.2fs (%.3f s/word)%n",
            key, words, seconds, seconds / words);
      }
    }
  }
}
