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
package com.integrallis.memory.spring.ai;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.core.projection.ProjectionPolicy;
import com.integrallis.memory.core.projection.ProjectionWriteBack;
import com.integrallis.memory.facade.Memory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springaicommunity.agent.tools.AutoMemoryTools;

/** #135: all six unmodified tools work through the facade's capped projection and write path. */
class CappedAutoMemoryToolsTest {
  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Principal SELF = Principal.user("jordan", "acme");
  private static final Instant NOW = Instant.parse("2026-12-18T12:00:00Z");

  @Test
  void allSixToolsKeepTheCapAndTheAdmittedHistory(@TempDir Path directory) throws Exception {
    var embedder =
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
    try (var memory =
        Memory.builder()
            .embedder(embedder)
            .clock(Clock.fixed(NOW, ZoneOffset.UTC))
            .projectionPolicy(ProjectionPolicy.capped(1))
            .build()) {
      for (var i = 1; i <= 4; i++) {
        memory.remember(
            SELF,
            MemoryRecord.create(
                "note-" + i,
                SCOPE,
                "semantic",
                "Note " + i + " stays available.",
                Map.of(WriteAuthority.KEY, "HUMAN"),
                NOW.minusSeconds(100 - i)));
      }
      memory.syncProjection(SELF, SCOPE, directory);
      var tools = AutoMemoryTools.builder().memoriesDir(directory).build();
      assertThat(tools.memoryView("MEMORY.md", null))
          .contains("(note-4.md)")
          .doesNotContain("(note-3.md)")
          .contains("(MORE-0.md)");
      assertThat(tools.memoryView("MORE-0.md", null)).contains("(note-3.md)");
      assertCapped(memory, directory);

      assertThat(tools.memoryRename("note-3.md", "renamed.md")).doesNotStartWith("Error");
      memory.syncProjection(SELF, SCOPE, directory);
      assertThat(directory.resolve("note-3.md")).exists();
      assertThat(directory.resolve("renamed.md")).doesNotExist();
      assertCapped(memory, directory);

      var changed = "Note three was corrected.";
      assertThat(
              tools.memoryStrReplace(
                  "note-3.md", "---\nNote 3 stays available.", "---\n" + changed))
          .doesNotStartWith("Error");
      var replaced = memory.syncProjection(SELF, SCOPE, directory);
      assertThat(replaced.of(ProjectionWriteBack.Kind.SUPERSEDED)).hasSize(1);
      assertThat(memory.engine().get(SCOPE, "note-3").orElseThrow().validity().isOpenValidity())
          .isFalse();
      assertThat(tools.memoryView("history/note-3.md", null)).contains("SUPERSEDED");
      assertCapped(memory, directory);

      var current = current(memory, changed);
      var file = current.id() + ".md";
      var line =
          tools
              .memoryView(file, null)
              .lines()
              .filter(value -> value.endsWith(changed))
              .reduce((first, last) -> last)
              .orElseThrow();
      var number = Integer.parseInt(line.strip().split("\\t")[0]);
      assertThat(tools.memoryInsert(file, number, "Keep the source history."))
          .doesNotStartWith("Error");
      assertThat(
              memory.syncProjection(SELF, SCOPE, directory).of(ProjectionWriteBack.Kind.SUPERSEDED))
          .hasSize(1);
      assertThat(current(memory, changed + "\nKeep the source history.").metadata())
          .containsEntry(WriteAuthority.KEY, "FILE_EDIT");
      assertCapped(memory, directory);

      assertThat(tools.memoryCreate("new-preference.md", "Prefer concise reviews.\n"))
          .doesNotStartWith("Error");
      assertThat(memory.syncProjection(SELF, SCOPE, directory).of(ProjectionWriteBack.Kind.CREATED))
          .hasSize(1);
      assertThat(current(memory, "Prefer concise reviews.").metadata())
          .containsEntry(WriteAuthority.KEY, "FILE_EDIT");
      assertCapped(memory, directory);

      assertThat(tools.memoryDelete("new-preference.md")).doesNotStartWith("Error");
      assertThat(
              memory.syncProjection(SELF, SCOPE, directory).of(ProjectionWriteBack.Kind.RETRACTED))
          .hasSize(1);
      assertThat(
              memory
                  .engine()
                  .get(SCOPE, "new-preference")
                  .orElseThrow()
                  .validity()
                  .isOpenValidity())
          .isFalse();
      assertThat(tools.memoryView("history/new-preference.md", null)).contains("RETRACTED");
      assertCapped(memory, directory);
      assertThat(memory.syncProjection(SELF, SCOPE, directory).changes()).isEmpty();
    }
  }

  private static MemoryRecord current(Memory memory, String text) {
    return memory.engine().records(SCOPE).stream()
        .filter(record -> record.validity().isOpenValidity() && record.content().equals(text))
        .findFirst()
        .orElseThrow();
  }

  private static void assertCapped(Memory memory, Path directory) throws Exception {
    var index = Files.readString(directory.resolve("MEMORY.md"));
    assertThat(index)
        .isEqualTo(memory.projection(SELF, SCOPE).get("MEMORY.md"))
        .contains("[More memories](MORE-0.md)");
    assertThat(index.lines().count()).isLessThanOrEqualTo(200);
    assertThat(index.getBytes(StandardCharsets.UTF_8).length).isLessThanOrEqualTo(25_000);
  }
}
