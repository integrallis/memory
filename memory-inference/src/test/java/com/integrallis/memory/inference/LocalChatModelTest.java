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
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import org.junit.jupiter.api.Test;

/** #134, models#392: what a local model's open refuses, and how a heap failure is reported. */
class LocalChatModelTest {

  @Test
  void runningOutOfHeapNamesTheBoundItRanUnderAndKeepsTheCause() {
    var cause = new OutOfMemoryError("Java heap space");
    var failure = LocalChatModel.outOfHeap("opening", "org.example:qwen:1", 8192, cause);

    assertThat(failure)
        .hasMessageContaining("org.example:qwen:1")
        .hasMessageContaining("maxContextLength 8192")
        .hasMessageContaining("ModelLoadOptions.maxContextLength")
        .hasMessageContaining("models#357")
        .hasCause(cause);
    assertThat(LocalChatModel.outOfHeap("opening", "org.example:qwen:1", 0, cause))
        .hasMessageContaining("maxContextLength unbounded");
  }

  @Test
  void aBlankCoordinateOrABatchBelowOneIsRefusedBeforeAnythingLoads() {
    assertThatIllegalArgumentException().isThrownBy(() -> LocalChatModel.open("modeljars:", 1, 0));
    assertThatIllegalArgumentException()
        .isThrownBy(() -> LocalChatModel.open("modeljars:org.example:x:1", 0, 0));
    assertThatIllegalArgumentException()
        .isThrownBy(() -> LocalChatModel.open("modeljars:org.example:x:1", 1, -1));
  }
}
