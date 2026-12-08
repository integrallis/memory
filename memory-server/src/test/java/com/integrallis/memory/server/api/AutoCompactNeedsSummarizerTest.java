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
package com.integrallis.memory.server.api;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.inference.Summarizer;
import com.integrallis.memory.facade.Memory;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

/**
 * {@code memory.server.sessions.auto-compact=true} with no summarizer is refused at start rather
 * than accepted: compaction folds turns into a summary and cannot run without one, so the server
 * would promote, never fold, and still report {@code sessionAutoCompact=true} on {@code /config} —
 * the declaration an arm checks with {@code --require sessionAutoCompact=true}.
 */
class AutoCompactNeedsSummarizerTest {

  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          return new float[] {1, 0};
        }

        @Override
        public int dimension() {
          return 2;
        }
      };

  @Test
  void autoCompactionWithoutASummarizerIsRefusedAtConstruction() {
    try (var memory = Memory.builder().embedder(EMBEDDER).build()) {
      var none = new StaticListableBeanFactory().getBeanProvider(Summarizer.class);
      assertThatThrownBy(
              () ->
                  new SessionController(
                      memory,
                      none,
                      new SessionCounters(),
                      com.integrallis.memory.api.inference.FactExtractor.none(),
                      com.integrallis.memory.core.types.TypeRegistry.withBuiltIns(),
                      60,
                      2,
                      true))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("auto-compact")
          .hasMessageContaining("summarizer");
    }
  }
}
