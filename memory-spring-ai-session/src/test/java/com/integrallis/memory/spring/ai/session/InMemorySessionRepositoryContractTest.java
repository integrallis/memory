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

import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import org.springframework.ai.session.SessionRepository;
import org.springframework.ai.test.session.AbstractSessionRepositoryContractTests;

/**
 * Spring AI 2.1.0's own contract for a {@link SessionRepository}, run unmodified against the
 * repository on memory's in-memory {@code DocumentStore} (#444). Every test of the contract makes
 * its own sessions with random ids, so one shared store serves the class.
 */
class InMemorySessionRepositoryContractTest extends AbstractSessionRepositoryContractTests {

  private static final MemorySessionRepository REPOSITORY =
      MemorySessionRepository.builder()
          .documents(new InMemoryDocumentStore())
          .tenant("contract")
          .build();

  @Override
  protected SessionRepository createRepository() {
    return REPOSITORY;
  }
}
