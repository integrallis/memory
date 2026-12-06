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
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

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
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Review of #606: the write path on a directory someone else can change. Symbolic links are refused
 * and never followed, a file outside the format refuses the whole sync before anything is admitted,
 * hidden files are ignored, an edit made while a sync runs is left for the next one, and a
 * retraction that rests only on {@code index.md} listing a file that is gone says so.
 */
class ProjectionWriteBackSafetyTest {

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

  private ProjectionWriteBack.Report apply() throws IOException {
    return apply(
        ProjectionWriteBack.Caller.unchecked(
            store,
            ProjectionScenario.SCOPE,
            MemoryStore.CandidateAccess.system("test: writes the engine directly")));
  }

  private ProjectionWriteBack.Report apply(ProjectionWriteBack.Caller caller) throws IOException {
    return ProjectionWriteBack.apply(
        store,
        ProjectionScenario.SCOPE,
        dir,
        text -> new float[] {0, 0, 1},
        AdmissionSettings.defaults(),
        NOW,
        WriteAuthority.FILE_EDIT,
        caller);
  }

  private void edit(String path, String from, String to) throws IOException {
    var file = dir.resolve(path);
    Files.writeString(file, Files.readString(file).replace(from, to));
  }

  private boolean current(String id) {
    return store.get(ProjectionScenario.SCOPE, id).orElseThrow().validity().isOpenValidity();
  }

  @Test
  void aSymlinkedHistoryDirectoryRefusesTheSyncBeforeAnythingIsAdmittedOrWrittenOutside()
      throws IOException {
    var outside = Files.createDirectories(root.resolve("outside"));
    try (var old = Files.list(dir.resolve("history"))) {
      for (var file : old.toList()) {
        Files.delete(file);
      }
    }
    Files.delete(dir.resolve("history"));
    Files.createSymbolicLink(dir.resolve("history"), outside);
    edit("a-note.md", "on Tuesdays", "on Wednesdays");
    var before = lines.size();

    assertThatIllegalStateException().isThrownBy(this::apply).withMessageContaining("history");

    assertThat(current("a-note")).isTrue();
    assertThat(lines).hasSize(before);
    try (var written = Files.list(outside)) {
      assertThat(written.toList()).isEmpty();
    }
  }

  @Test
  void aFileSymlinkIsARefusedChangeNamingTheFileAndIsNeverRead() throws IOException {
    var secret = Files.writeString(root.resolve("credentials"), "aws_secret_access_key = abc123\n");
    Files.createSymbolicLink(dir.resolve("creds.md"), secret);

    var report = apply();

    assertThat(report.of(Kind.REFUSED))
        .singleElement()
        .satisfies(
            change -> {
              assertThat(change.path()).isEqualTo("creds.md");
              assertThat(change.detail()).contains("symbolic link");
            });
    assertThat(store.get(ProjectionScenario.SCOPE, "creds")).isEmpty();
    assertThat(Files.isSymbolicLink(dir.resolve("creds.md"))).isTrue();
    assertThat(Files.readString(secret)).isEqualTo("aws_secret_access_key = abc123\n");
  }

  @Test
  void aSymlinkInPlaceOfARecordsFileIsRefusedNeitherRetractedNorWrittenThrough()
      throws IOException {
    var victim = Files.writeString(root.resolve("victim.txt"), "VICTIM\n");
    Files.delete(dir.resolve("a-note.md"));
    Files.createSymbolicLink(dir.resolve("a-note.md"), victim);

    var report = apply();

    assertThat(report.of(Kind.REFUSED)).extracting(c -> c.path()).containsExactly("a-note.md");
    assertThat(report.of(Kind.RETRACTED)).isEmpty();
    assertThat(current("a-note")).isTrue();
    assertThat(Files.readString(victim)).isEqualTo("VICTIM\n");
    assertThat(Files.isSymbolicLink(dir.resolve("a-note.md"))).isTrue();
  }

  @Test
  void aFileOutsideTheFormatRefusesTheWholeSyncBeforeAnyAdmission() throws IOException {
    edit("a-note.md", "on Tuesdays", "on Wednesdays");
    Files.writeString(dir.resolve("a-note.md~"), "an editor's backup");
    var before = lines.size();

    assertThatIllegalStateException().isThrownBy(this::apply).withMessageContaining("a-note.md~");

    assertThat(current("a-note")).isTrue();
    assertThat(lines).hasSize(before);
  }

  @Test
  void hiddenFilesAreIgnored() throws IOException {
    edit("a-note.md", "on Tuesdays", "on Wednesdays");
    Files.writeString(dir.resolve(".DS_Store"), "finder");
    Files.writeString(dir.resolve("history/.a-note.md.swp"), "vim");

    var report = apply();

    assertThat(report.of(Kind.SUPERSEDED)).extracting(c -> c.recordId()).containsExactly("a-note");
    assertThat(dir.resolve(".DS_Store")).exists();
    assertThat(dir.resolve("history/.a-note.md.swp")).exists();
  }

  @Test
  void anEditMadeWhileTheSyncRunsIsLeftForTheNextSync() throws IOException {
    var calls = new AtomicInteger();
    var caller =
        new ProjectionWriteBack.Caller(
            java.util.function.UnaryOperator.identity(),
            record -> {},
            MemoryStore.CandidateAccess.system("test: an agent edits during the sync"),
            () -> {
              if (calls.incrementAndGet() == 2) {
                // After the changes were read, before the re-render: an agent keeps working.
                try {
                  Files.writeString(dir.resolve("late-note.md"), "Written mid-sync.\n");
                  edit("a-note.md", "on Tuesdays", "on Fridays");
                } catch (IOException e) {
                  throw new java.io.UncheckedIOException(e);
                }
              }
              return new ProjectionWriteBack.Snapshot(
                  store.records(ProjectionScenario.SCOPE),
                  store.journalEntries(ProjectionScenario.SCOPE),
                  store.constructionOf(ProjectionScenario.SCOPE));
            });

    apply(caller);

    assertThat(Files.readString(dir.resolve("a-note.md"))).contains("on Fridays");
    assertThat(dir.resolve("late-note.md")).exists();

    var next = apply();

    assertThat(next.of(Kind.SUPERSEDED)).extracting(c -> c.recordId()).containsExactly("a-note");
    assertThat(next.of(Kind.CREATED)).extracting(c -> c.recordId()).containsExactly("late-note");
  }

  /**
   * Owner decision 2026-12-06: the projection is committed, so a teammate's commit can delete a
   * file or list one in {@code index.md}. A retraction that rests on the index listing a file that
   * is not there says so in its detail, so it is never silent.
   */
  @Test
  void aRetractionBecauseTheIndexListsAMissingFileSaysSo() throws IOException {
    seed("b-note", "Beta, admitted after the render.");
    var index = dir.resolve("index.md");
    Files.writeString(index, Files.readString(index) + "- [b-note](b-note.md) - forged\n");

    var report = apply();

    assertThat(report.of(Kind.RETRACTED))
        .singleElement()
        .satisfies(
            change -> {
              assertThat(change.recordId()).isEqualTo("b-note");
              assertThat(change.detail()).contains("listed in index.md, file missing");
            });
  }
}
