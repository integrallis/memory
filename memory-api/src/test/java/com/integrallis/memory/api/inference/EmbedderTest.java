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
package com.integrallis.memory.api.inference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import java.util.List;
import org.junit.jupiter.api.Test;

/** Specification for the {@link Embedder} defaults. */
class EmbedderTest {

  /** A fixed-length embedder whose output depends only on the text. */
  private static final Embedder FIXED = text -> new float[] {text.length(), 0, 0};

  @Test
  void embedAll_preservesInputOrder() {
    var vectors = FIXED.embedAll(List.of("a", "bb", "ccc"));

    assertThat(vectors).hasSize(3);
    assertThat(vectors.get(0)[0]).isEqualTo(1f);
    assertThat(vectors.get(1)[0]).isEqualTo(2f);
    assertThat(vectors.get(2)[0]).isEqualTo(3f);
  }

  @Test
  void embedAll_ofNothingYieldsNothing() {
    assertThat(FIXED.embedAll(List.of())).isEmpty();
  }

  @Test
  void embedAll_returnsAnImmutableList() {
    assertThat(FIXED.embedAll(List.of("a"))).isUnmodifiable();
  }

  @Test
  void dimension_isDerivedFromTheVectorLength() {
    assertThat(FIXED.dimension()).isEqualTo(3);
  }

  @Test
  void anImplementationMayDeclareItsDimensionDirectly() {
    var declared =
        new Embedder() {
          @Override
          public float[] embed(String text) {
            return new float[768];
          }

          @Override
          public int dimension() {
            return 768;
          }
        };

    assertThat(declared.dimension()).isEqualTo(768);
  }

  @Test
  void embedAll_rejectsNull() {
    assertThatNullPointerException().isThrownBy(() -> FIXED.embedAll(null));
  }
}
