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

import com.integrallis.memory.core.WindowedEmbedder;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.modeljars.ModelJar;
import org.modeljars.ModelJars;
import org.modeljars.ModelLoadOptions;

/**
 * Review of PR #477 at 9ef87003: ModelJarsEmbedder now wraps every model RuntimeException in
 * InferenceFailedException except an IllegalArgumentException whose message contains "context
 * length". WindowedEmbedder (#65) splits a text only on IllegalArgumentException, so an over-long
 * text must still reach it as one, on both server embedder tiers.
 */
class Review477cLongTextStillSplitsTest {

  @ParameterizedTest
  @ValueSource(
      strings = {
        "org.modeljars.huggingface:second-state.all-minilm-l6-v2-embedding-gguf.q4_k_m:2.0.0-q4_k_m.2",
        "org.modeljars.huggingface:ggml-org.embeddinggemma-300m-gguf.q8_0:3.0.0-q8_0.1"
      })
  void anOverLongTextIsSplitNotFailed(String coordinate) {
    ModelJarsEmbedder embedder;
    var fetchWeights = "true".equals(System.getenv("MEMORY_FETCH_TEST_WEIGHTS"));
    try {
      embedder =
          new ModelJarsEmbedder(
              ModelJars.openEmbedding(
                  ModelJar.of(coordinate),
                  ModelLoadOptions.builder().offline(!fetchWeights).build()),
              coordinate);
    } catch (RuntimeException | LinkageError e) {
      if (System.getenv("CI") != null || fetchWeights) {
        throw new IllegalStateException(
            "required long-text embedding fixture could not load: " + coordinate, e);
      }
      abort("offline embedding fixture unavailable: " + coordinate + ": " + e);
      return;
    }
    try (embedder) {
      var windowed = WindowedEmbedder.over(embedder);
      var text = "The quarterly ledger was reconciled by the night batch. ".repeat(400);
      var vector = windowed.embed(text);
      assertThat(vector).hasSize(embedder.dimension());
      assertThat(windowed.stats().splitTexts()).isPositive();
    }
  }
}
