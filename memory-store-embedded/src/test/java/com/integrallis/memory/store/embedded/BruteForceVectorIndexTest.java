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
package com.integrallis.memory.store.embedded;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.within;

import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.store.VectorIndex;
import org.junit.jupiter.api.Test;

/** Verifies {@link BruteForceVectorIndex} against the shared {@link VectorIndexContract}. */
class BruteForceVectorIndexTest extends com.integrallis.memory.api.store.VectorIndexContract {

  @Override
  protected VectorIndex createIndex(int dimension) {
    return new BruteForceVectorIndex(dimension);
  }

  @Test
  void constructor_rejectsANonPositiveDimension() {
    assertThatIllegalArgumentException().isThrownBy(() -> new BruteForceVectorIndex(0));
    assertThatIllegalArgumentException().isThrownBy(() -> new BruteForceVectorIndex(-1));
  }

  @Test
  void score_isCosineSimilarity() {
    index().upsert(record("same", MemoryType.SEMANTIC), new float[] {1, 0, 0});
    index().upsert(record("orthogonal", MemoryType.SEMANTIC), new float[] {0, 1, 0});
    index().upsert(record("opposite", MemoryType.SEMANTIC), new float[] {-1, 0, 0});
    index().commit();

    var hits = index().search(new float[] {1, 0, 0}, 3);

    assertThat(hits.get(0).score()).isCloseTo(1.0f, within(1e-6f));
    assertThat(hits.get(1).score()).isCloseTo(0.0f, within(1e-6f));
    assertThat(hits.get(2).score()).isCloseTo(-1.0f, within(1e-6f));
  }

  @Test
  void zeroVector_hasNoDirectionAndScoresZero() {
    index().upsert(record("zero", MemoryType.SEMANTIC), new float[] {0, 0, 0});
    index().commit();

    assertThat(index().search(new float[] {1, 0, 0}, 1).getFirst().score())
        .isCloseTo(0.0f, within(1e-6f));
  }

  @Test
  void indexedVectorIsCopied_soLaterMutationOfTheCallersArrayCannotCorruptIt() {
    var vector = new float[] {1, 0, 0};
    index().upsert(record("a", MemoryType.SEMANTIC), vector);
    index().commit();

    vector[0] = 99; // the caller reuses its buffer

    assertThat(index().search(new float[] {1, 0, 0}, 1).getFirst().score())
        .isCloseTo(1.0f, within(1e-6f));
  }
}
