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
package com.integrallis.memory.spring.ai.session;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import org.springframework.ai.session.SessionRepository;
import org.springframework.ai.test.session.AbstractSessionRepositoryContractTests;

/**
 * The semantic wrapper (#443) delegates everything but search, so with a semantic channel that
 * finds nothing (an embedder that relates no two texts) it must pass Spring AI 2.1.0's contract
 * unmodified, search included: its keyword part is the reference answer.
 */
class SemanticSearchDelegationContractTest extends AbstractSessionRepositoryContractTests {

  private static final Embedder RELATES_NOTHING =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          return new float[] {0, 0};
        }

        @Override
        public int dimension() {
          return 2;
        }
      };

  private static final SessionRepository REPOSITORY =
      SemanticSearchSessionRepository.builder()
          .delegate(
              MemorySessionRepository.builder()
                  .documents(new InMemoryDocumentStore())
                  .tenant("contract")
                  .build())
          .embedder(RELATES_NOTHING)
          .minSimilarity(0.5)
          .build();

  @Override
  protected SessionRepository createRepository() {
    return REPOSITORY;
  }
}
