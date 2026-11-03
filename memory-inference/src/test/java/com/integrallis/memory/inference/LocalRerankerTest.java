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

import java.util.List;
import org.junit.jupiter.api.Test;

/** #134: local model selection and reranker ordering, without loading a model. */
class LocalRerankerTest {

  @Test
  void ordersByDescendingScoreKeepingInputOrderForTies() {
    assertThat(LocalReranker.order(List.of(0.1, 0.9, 0.5, 0.9, -2.0)))
        .containsExactly(1, 3, 2, 0, 4);
    assertThat(LocalReranker.order(List.of())).isEmpty();
  }

  @Test
  void onlyAModeljarsPrefixedIdSelectsALocalModel() {
    assertThat(LocalChatModel.isLocal("modeljars:org.modeljars.huggingface:x:1")).isTrue();
    assertThat(LocalChatModel.isLocal("gpt-4o-mini-2024-07-18")).isFalse();
    assertThat(LocalChatModel.isLocal(null)).isFalse();
  }
}
