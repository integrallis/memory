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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class StrictFileDocumentStoreTest {
  @TempDir Path directory;

  @Test
  void strictRecoveryKeepsSyncedRecordsAndRejectsTornTail() throws Exception {
    var log = directory.resolve("history.log");
    try (var store = FileDocumentStore.strict(log)) {
      store.syncEveryWrite(true);
      assertThat(store.putIfAbsent("event-1", "literal\nvalue")).isTrue();
      assertThat(store.putIfAbsent("event-1", "different")).isFalse();
    }
    try (var reopened = FileDocumentStore.strict(log)) {
      assertThat(reopened.get("event-1")).contains("literal\nvalue");
    }
    Files.writeString(log, "1:P 20:unfinished", java.nio.file.StandardOpenOption.APPEND);
    assertThatThrownBy(() -> FileDocumentStore.strict(log))
        .isInstanceOf(IllegalStateException.class);
    try (var legacy = new FileDocumentStore(log)) {
      assertThat(legacy.get("event-1")).contains("literal\nvalue");
    }
  }

  @Test
  void strictRecoveryRejectsUnknownOperationsAndTrailingData() throws Exception {
    for (String line : java.util.List.of("1:X 1:k 0: 1:v\n", "1:P 1:k 0: 1:v extra\n")) {
      var log = directory.resolve("bad" + line.hashCode());
      Files.writeString(log, line);
      assertThatThrownBy(() -> FileDocumentStore.strict(log))
          .isInstanceOf(IllegalStateException.class);
    }
  }
}
