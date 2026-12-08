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
package com.integrallis.memory.core.projection;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.admission.AdmissionJournal;
import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.core.projection.ProjectionWriteBack.Kind;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * #623: a missing file counts as a deletion only when this machine's last render wrote it. The
 * projection is committed (owner decision 2026-12-06), so {@code index.md} is not evidence of what
 * was rendered here: a teammate's commit, or a forged line, could list any record. The render
 * records the files it wrote in a git-ignored state file, and the write path reads that instead.
 */
class ProjectionRenderStateTest {

  private static final Instant NOW = Instant.parse("2026-05-01T12:00:00Z");

  @TempDir Path root;
  private Path dir;
  private final List<AdmissionJournal.Entry> lines = new ArrayList<>();
  private MemoryStore store;

  @BeforeEach
  void setUp() throws IOException {
    store = ProjectionScenario.seed(lines);
    seed("a-note", "Deploys happen on Tuesdays.");
    dir = root.resolve("projection");
    Projection.render(store, ProjectionScenario.SCOPE, dir);
  }

  @AfterEach
  void tearDown() {
    store.close();
  }

  private void seed(String id, String text) {
    store.remember(
        MemoryRecord.create(
            id,
            ProjectionScenario.SCOPE,
            MemoryType.SEMANTIC,
            text,
            Map.of(WriteAuthority.KEY, "HUMAN"),
            NOW.minusSeconds(60)),
        new float[] {0, 0, 1});
  }

  private ProjectionWriteBack.Report apply(Path at) throws IOException {
    return ProjectionWriteBack.apply(
        store,
        ProjectionScenario.SCOPE,
        at,
        text -> new float[] {0, 0, 1},
        AdmissionSettings.defaults(),
        NOW,
        WriteAuthority.FILE_EDIT,
        ProjectionWriteBack.Caller.unchecked(
            store,
            ProjectionScenario.SCOPE,
            MemoryStore.CandidateAccess.system("test: writes the engine directly")),
        ProjectionWriteBack.DeletionEvidence.RENDER_STATE);
  }

  private boolean current(String id) {
    return store.get(ProjectionScenario.SCOPE, id).orElseThrow().validity().isOpenValidity();
  }

  /** A forged or committed index line naming a record this machine never rendered. */
  @Test
  void aForgedIndexLineForAFileNeverRenderedHereRetractsNothing() throws IOException {
    seed("b-note", "Beta, admitted after the render.");
    var index = dir.resolve("index.md");
    Files.writeString(index, Files.readString(index) + "- [b-note](b-note.md) - forged\n");

    var report = apply(dir);

    assertThat(report.of(Kind.RETRACTED)).isEmpty();
    assertThat(current("b-note")).isTrue();
    assertThat(dir.resolve("b-note.md")).exists();
  }

  /** An index committed with every record listed, every record file then removed by a commit. */
  @Test
  void aCommittedIndexListingFilesThisMachineDidNotRenderRetractsNothing() throws IOException {
    seed("b-note", "Beta, admitted after the render.");
    seed("c-note", "Gamma, admitted after the render.");
    var index = dir.resolve("index.md");
    Files.writeString(
        index,
        Files.readString(index)
            + "- [b-note](b-note.md) - committed\n- [c-note](c-note.md) - committed\n");

    var report = apply(dir);

    assertThat(report.of(Kind.RETRACTED)).isEmpty();
    assertThat(current("b-note")).isTrue();
    assertThat(current("c-note")).isTrue();
  }

  /**
   * Review of #650: the state file is git-ignored, so checking out an older commit leaves it while
   * git removes the files added since. Rendered a, b and c, then an older commit holding only a and
   * its index: nothing is retracted, because the index on disk no longer lists b and c.
   */
  @Test
  void checkingOutAnOlderCommitRetractsNothing() throws IOException {
    var olderIndex = Files.readString(dir.resolve("index.md"));
    seed("b-note", "Beta, added on the branch.");
    seed("c-note", "Gamma, added on the branch.");
    apply(dir);
    assertThat(dir.resolve("b-note.md")).exists();
    assertThat(RenderState.read(dir))
        .hasValueSatisfying(f -> assertThat(f).contains("a-note.md", "b-note.md", "c-note.md"));
    // git checkout <older>: the committed files go back, the ignored state file stays.
    Files.writeString(dir.resolve("index.md"), olderIndex);
    Files.delete(dir.resolve("b-note.md"));
    Files.delete(dir.resolve("c-note.md"));

    var report = apply(dir);

    assertThat(report.of(Kind.RETRACTED)).isEmpty();
    assertThat(current("b-note")).isTrue();
    assertThat(current("c-note")).isTrue();
    assertThat(dir.resolve("b-note.md")).exists();
  }

  /** A real deletion: the file the last local render wrote is gone. */
  @Test
  void aDeletedFileTheLastLocalRenderWroteIsStillRetracted() throws IOException {
    Files.delete(dir.resolve("a-note.md"));

    var report = apply(dir);

    assertThat(report.of(Kind.RETRACTED))
        .singleElement()
        .satisfies(
            change -> {
              assertThat(change.recordId()).isEqualTo("a-note");
              assertThat(change.detail()).isEqualTo(ProjectionWriteBack.RETRACTED_LOCAL_DETAIL);
            });
    assertThat(current("a-note")).isFalse();
  }

  /**
   * A fresh clone carries the committed projection but not the ignored state file: it counts no
   * deletion until its first render here, which restores the file; after that, deleting it
   * retracts.
   */
  @Test
  void aFreshCloneCountsNoDeletionUntilItsFirstLocalRender() throws IOException {
    var clone = root.resolve("clone");
    Files.createDirectories(clone.resolve("history"));
    try (var files = Files.walk(dir)) {
      for (var file : files.filter(Files::isRegularFile).toList()) {
        var rel = dir.relativize(file);
        if (!rel.getFileName().toString().startsWith(".")) {
          Files.copy(file, clone.resolve(rel));
        }
      }
    }
    assertThat(clone.resolve(RenderState.FILE)).doesNotExist();
    Files.delete(clone.resolve("a-note.md"));

    var first = apply(clone);

    assertThat(first.of(Kind.RETRACTED)).isEmpty();
    assertThat(current("a-note")).isTrue();
    assertThat(clone.resolve("a-note.md")).exists();
    assertThat(clone.resolve(RenderState.FILE)).exists();

    Files.delete(clone.resolve("a-note.md"));
    var second = apply(clone);

    assertThat(second.of(Kind.RETRACTED)).extracting(c -> c.recordId()).containsExactly("a-note");
  }

  /**
   * The state file names the directory it was written for (owner decision 2026-12-07): a copy of it
   * in another directory, the state file included, counts no deletion there until that directory's
   * own first render.
   */
  @Test
  void aStateFileCopiedToAnotherDirectoryCountsNoDeletion() throws IOException {
    var copy = root.resolve("copy");
    Files.createDirectories(copy.resolve("history"));
    try (var files = Files.walk(dir)) {
      for (var file : files.filter(Files::isRegularFile).toList()) {
        Files.copy(file, copy.resolve(dir.relativize(file)));
      }
    }
    assertThat(copy.resolve(RenderState.FILE)).exists();
    assertThat(RenderState.read(copy)).isEmpty();
    Files.delete(copy.resolve("a-note.md"));

    var first = apply(copy);

    assertThat(first.of(Kind.RETRACTED)).isEmpty();
    assertThat(current("a-note")).isTrue();
    assertThat(copy.resolve("a-note.md")).exists();
    assertThat(RenderState.read(copy)).hasValueSatisfying(f -> assertThat(f).contains("a-note.md"));

    Files.delete(copy.resolve("a-note.md"));
    var second = apply(copy);

    assertThat(second.of(Kind.RETRACTED)).extracting(c -> c.recordId()).containsExactly("a-note");
  }

  /** The state file lists what the render wrote, current and closed, and no navigation file. */
  @Test
  void theRenderRecordsTheRecordFilesItWrote() throws IOException {
    assertThat(RenderState.read(dir))
        .hasValueSatisfying(
            files ->
                assertThat(files)
                    .contains("a-note.md")
                    .doesNotContain("index.md", "MEMORY.md", "log.md"));
  }

  /**
   * Over REST the directory is a temporary one with no state; there the index is the evidence, as
   * before, and the retraction says so.
   */
  @Test
  void underIndexEvidenceAListedMissingFileIsRetractedAndSaysSo() throws IOException {
    seed("b-note", "Beta, admitted after the render.");
    var index = dir.resolve("index.md");
    Files.writeString(index, Files.readString(index) + "- [b-note](b-note.md) - listed\n");

    var report =
        ProjectionWriteBack.apply(
            store,
            ProjectionScenario.SCOPE,
            dir,
            text -> new float[] {0, 0, 1},
            AdmissionSettings.defaults(),
            NOW,
            WriteAuthority.FILE_EDIT,
            ProjectionWriteBack.Caller.unchecked(
                store,
                ProjectionScenario.SCOPE,
                MemoryStore.CandidateAccess.system("test: writes the engine directly")),
            ProjectionWriteBack.DeletionEvidence.INDEX);

    assertThat(report.of(Kind.RETRACTED))
        .singleElement()
        .satisfies(
            change -> assertThat(change.detail()).isEqualTo(ProjectionWriteBack.RETRACTED_DETAIL));
  }
}
