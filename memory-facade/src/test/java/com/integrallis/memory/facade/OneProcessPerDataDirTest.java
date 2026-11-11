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
package com.integrallis.memory.facade;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.inference.Embedder;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class OneProcessPerDataDirTest {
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
      };

  private Memory open(Path path) {
    return Memory.builder().embedder(EMBEDDER).persistentIn(path).build();
  }

  @Test
  void aSecondOpenOfTheSameDataDirectoryIsRefused() {
    try (var first = open(directory)) {
      assertThat(first.sessions()).isNotNull();
      assertThatThrownBy(() -> open(directory))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("writer.lock")
          .hasMessageContaining("another memory process");
    }
    try (var reopened = open(directory)) {
      assertThat(reopened.sessions()).isNotNull();
    }
  }

  @Test
  void anAbandonedBuilderOpensNothing() {
    var path = directory.resolve("unused");
    Memory.builder().persistentIn(path);
    assertThat(path).doesNotExist();
    assertThatThrownBy(() -> Memory.builder().persistentIn(path).build())
        .isInstanceOf(IllegalStateException.class);
    assertThat(path).doesNotExist();
  }

  @Test
  void aSymlinkAliasCannotOpenASecondWriter() throws Exception {
    var actual = Files.createDirectory(directory.resolve("actual"));
    var alias = Files.createSymbolicLink(directory.resolve("alias"), actual);
    try (var first = open(actual)) {
      assertThat(first.sessions()).isNotNull();
      assertThatThrownBy(() -> open(alias)).isInstanceOf(IllegalStateException.class);
      assertThatThrownBy(() -> open(actual)).isInstanceOf(IllegalStateException.class);
    }
    try (var reopened = open(alias)) {
      assertThat(reopened.sessions()).isNotNull();
    }
  }

  @Test
  void aFailedStoreOpenReleasesTheLock() throws Exception {
    Files.createDirectory(directory.resolve("sessions.log"));
    assertThatThrownBy(() -> open(directory)).isInstanceOf(java.io.UncheckedIOException.class);
    Files.delete(directory.resolve("sessions.log"));
    try (var reopened = open(directory)) {
      assertThat(reopened.sessions()).isNotNull();
    }
  }

  @Test
  void closingAnOldOwnerTwiceDoesNotReleaseTheNewOwnersLock() {
    var first = open(directory);
    first.close();
    try (var second = open(directory)) {
      assertThat(second.sessions()).isNotNull();
      first.close();
      assertThatThrownBy(() -> open(directory)).isInstanceOf(IllegalStateException.class);
    }
  }

  @Test
  void aFailedResourceCloseStillReleasesTheDirectoryLock() {
    var attachments =
        new com.integrallis.memory.store.embedded.FileDocumentStore(
            directory.resolve("attachments.log"));
    var memory =
        Memory.builder()
            .embedder(EMBEDDER)
            .persistentIn(directory)
            .attachmentStore(attachments)
            .build();
    attachments.close();
    assertThatThrownBy(memory::close).isInstanceOf(java.io.UncheckedIOException.class);
    try (var reopened = open(directory)) {
      assertThat(reopened.sessions()).isNotNull();
    }
  }
}
