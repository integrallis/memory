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

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterAll;
import org.springframework.ai.session.SessionRepository;
import org.springframework.ai.test.session.AbstractSessionRepositoryContractTests;

/**
 * The same unmodified Spring AI 2.1.0 contract against the repository a Spring application gets
 * with {@code integrallis.memory.data-dir} set: memory-store-embedded's append-only log on disk
 * (#444).
 */
class PersistentSessionRepositoryContractTest extends AbstractSessionRepositoryContractTests {

  private static final Path DIRECTORY;
  private static final MemorySessionRepository REPOSITORY;

  static {
    try {
      DIRECTORY = Files.createTempDirectory("session-contract");
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    REPOSITORY = MemorySessionRepository.builder().persistentIn(DIRECTORY).tenant("acme").build();
  }

  @AfterAll
  static void close() {
    REPOSITORY.close();
  }

  @Override
  protected SessionRepository createRepository() {
    return REPOSITORY;
  }
}
