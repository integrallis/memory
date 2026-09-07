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
package com.integrallis.memory.store.vectors;

import com.integrallis.memory.api.store.VectorIndex;
import com.integrallis.memory.api.store.VectorIndexContract;

/**
 * The vectors-backed index, held to exactly the contract brute force is held to.
 *
 * <p>This is the reason {@code VectorIndexContract} moved out of {@code memory-store-embedded}: two
 * implementations of an SPI is the moment "does the new one behave like the old one" needs a shared
 * answer. The filter cases carry the weight — brute force evaluates {@code MemoryFilter} in Java
 * while this pushes it into the vectors library's own algebra, and a translation that is subtly
 * wrong does not fail, it returns slightly incorrect results forever.
 */
class VectorCollectionIndexTest extends VectorIndexContract {

  @Override
  protected VectorIndex createIndex(int dimension) {
    return VectorCollectionIndex.inMemory(dimension);
  }
}
