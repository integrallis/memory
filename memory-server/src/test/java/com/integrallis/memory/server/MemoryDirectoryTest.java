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
package com.integrallis.memory.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.inference.EmbedderIdentity;
import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.store.embedded.StoreDirectoryLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.annotation.Bean;

class MemoryDirectoryTest {
  @TempDir Path directory;
  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          return new float[] {1, 0, 0};
        }

        @Override
        public int dimension() {
          return 3;
        }

        @Override
        public Optional<EmbedderIdentity> identity() {
          return Optional.of(EmbedderIdentity.ofCoordinate("org.example:lock-test:1"));
        }
      };

  @TestConfiguration
  static class Toys {
    @Bean
    Embedder embedder() {
      return EMBEDDER;
    }
  }

  private WebApplicationContextRunner server() {
    return new WebApplicationContextRunner()
        .withUserConfiguration(MemoryServerConfig.class, Toys.class)
        .withPropertyValues(
            "spring.profiles.active=test",
            "memory.server.facts.enabled=false",
            "memory.server.data-dir=" + directory,
            "memory.server.index=brute");
  }

  @Test
  void aRefusedServerCannotRebuildTheOwnersVectors() throws Exception {
    var vectors = Files.createDirectories(directory.resolve("vectors"));
    var marker = vectors.resolve("owners-data");
    Files.writeString(marker, "must survive refused startup");
    try (var owner = Memory.builder().embedder(EMBEDDER).persistentIn(directory).build()) {
      assertThat(owner.sessions()).isNotNull();
      server()
          .withPropertyValues("memory.server.index=vectors", "memory.server.vectors.rebuild=true")
          .run(
              context -> {
                assertThat(context).hasFailed();
                assertThat(context.getStartupFailure())
                    .hasRootCauseInstanceOf(StoreDirectoryLock.BusyException.class);
                assertThat(marker).hasContent("must survive refused startup");
              });
    }
  }

  @Test
  void contextCloseReleasesTheLockAfterClosingMemory() {
    server()
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              context
                  .getBean(Memory.class)
                  .erase(
                      com.integrallis.memory.api.security.Principal.user("riley", "acme"),
                      com.integrallis.memory.api.model.MemoryScope.of("acme", "riley"),
                      "server-lock-erasure");
              assertThatThrownBy(
                      () -> Memory.builder().embedder(EMBEDDER).persistentIn(directory).build())
                  .isInstanceOf(StoreDirectoryLock.BusyException.class);
            });
    try (var reopened = Memory.builder().embedder(EMBEDDER).persistentIn(directory).build()) {
      assertThat(reopened.sessions()).isNotNull();
      assertThat(reopened.erasureStatus("acme", "server-lock-erasure")).isPresent();
    }
  }
}
