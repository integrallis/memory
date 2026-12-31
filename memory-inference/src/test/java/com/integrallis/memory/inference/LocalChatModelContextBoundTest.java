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

import org.junit.jupiter.api.Test;
import org.modeljars.ModelLoadOptions;

/**
 * models#392, ModelJars#277: a local chat model's context bound is a per-load option, not the
 * JVM-global {@code models.purejava.maxContextLength}. Two models in one JVM, an extractor and a
 * summarizer say, each get the bound they were opened with, and opening them neither sets nor
 * depends on the global property. Real weights: SmolLM2 360M, already this module's chat fixture.
 */
class LocalChatModelContextBoundTest {

  private static final String SMOLLM2 =
      "modeljars:org.modeljars.huggingface:huggingfacetb.smollm2-360m-instruct-gguf.q8_0:2.0.0-q8_0.1";

  private static final String PROPERTY = ModelLoadOptions.MAX_CONTEXT_LENGTH_PROPERTY;

  @Test
  void twoModelsInOneJvmEachGetTheirOwnContextBound() {
    assertThat(System.getProperty(PROPERTY)).as("precondition: no global bound").isNull();
    try (var extractor = openOrSkip(1024);
        var summarizer = openOrSkip(2048)) {
      assertThat(extractor.maxContextLength()).isEqualTo(1024);
      assertThat(summarizer.maxContextLength()).isEqualTo(2048);
      // What the runtime actually sized, read off each runtime, not what was asked for.
      assertThat(extractor.contextCapacity()).isEqualTo(1024);
      assertThat(summarizer.contextCapacity()).isEqualTo(2048);
      assertThat(System.getProperty(PROPERTY)).as("opening set the global property").isNull();
    }
  }

  @Test
  void aJvmWidePropertyDoesNotReplaceAPerLoadBound() {
    var previous = System.getProperty(PROPERTY);
    System.setProperty(PROPERTY, "512");
    try (var model = openOrSkip(1536)) {
      assertThat(model.contextCapacity()).isEqualTo(1536);
      assertThat(System.getProperty(PROPERTY)).isEqualTo("512");
    } finally {
      if (previous == null) {
        System.clearProperty(PROPERTY);
      } else {
        System.setProperty(PROPERTY, previous);
      }
    }
  }

  private static LocalChatModel openOrSkip(int maxContextLength) {
    var fetchWeights = "true".equals(System.getenv("MEMORY_FETCH_TEST_WEIGHTS"));
    try {
      return LocalChatModel.open(SMOLLM2, 1, maxContextLength, !fetchWeights);
    } catch (RuntimeException | LinkageError e) {
      if (System.getenv("CI") != null || fetchWeights) {
        throw new IllegalStateException("required chat fixture could not load: " + SMOLLM2, e);
      }
      abort("offline chat fixture unavailable: " + SMOLLM2 + ": " + e);
      throw new AssertionError("unreachable");
    }
  }
}
