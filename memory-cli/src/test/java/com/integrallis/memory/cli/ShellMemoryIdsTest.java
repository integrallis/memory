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
package com.integrallis.memory.cli;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ShellMemoryIdsTest {
  @Test
  void collectsOnlyKnownMemoryResultsAndNeverSharesSessions() {
    var ids = new ShellMemoryIds();
    ids.observe(CliDocument.of("memory", Map.of("id", "one"), ""));
    for (var kind : List.of("remembered", "updated", "retracted")) {
      ids.observe(CliDocument.of(kind, Map.of("memory", Map.of("id", kind)), ""));
    }
    for (var kind : List.of("memories", "recall", "history", "blame")) {
      ids.observe(CliDocument.of(kind, Map.of("items", List.of(Map.of("id", kind))), ""));
    }
    ids.observe(CliDocument.of("task", Map.of("id", "not-a-memory"), ""));
    ids.observe(CliDocument.of("forget-preview", Map.of(), ""));

    assertThat(ids.values())
        .containsExactly(
            "one", "remembered", "updated", "retracted", "memories", "recall", "history", "blame");
    assertThat(new ShellMemoryIds().values()).isEmpty();
  }

  @Test
  void boundsTheCacheByRecencyAndClearsAfterErasure() {
    var ids = new ShellMemoryIds();
    for (var n = 0; n < ShellMemoryIds.LIMIT; n++) {
      ids.observe(CliDocument.of("memory", Map.of("id", "id-" + n), ""));
    }
    ids.observe(CliDocument.of("memory", Map.of("id", "id-0"), ""));
    ids.observe(CliDocument.of("memory", Map.of("id", "new"), ""));
    assertThat(ids.values())
        .hasSize(ShellMemoryIds.LIMIT)
        .contains("id-0", "new")
        .doesNotContain("id-1");
    ids.observe(CliDocument.of("forgotten", Map.of(), ""));
    assertThat(ids.values()).isEmpty();
  }

  @Test
  void rejectsUnsafeAndOversizedCompletionCandidates() {
    var ids = new ShellMemoryIds();
    for (var id :
        List.of("", " ", "line\nbreak", "escape\u001b[31m", "bidi\u202e", "x".repeat(257))) {
      ids.observe(CliDocument.of("memory", Map.of("id", id), ""));
    }
    assertThat(ids.values()).isEmpty();
  }
}
