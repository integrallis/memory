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
 * #15 surfaces: the write path as a caller reaches it (memory-facade's {@code syncProjection}),
 * with the caller's admission and retirement checks and the caller's own snapshot of the scope.
 */
class ProjectionWriteBackCallerTest {

  private static final Instant NOW = Instant.parse("2026-05-01T12:00:00Z");

  @TempDir Path dir;
  private final List<AdmissionJournal.Entry> lines = new ArrayList<>();
  private MemoryStore store;

  @BeforeEach
  void setUp() throws IOException {
    store = ProjectionScenario.seed(lines);
    Projection.render(store, ProjectionScenario.SCOPE, dir);
  }

  @AfterEach
  void tearDown() {
    store.close();
  }

  private void edit(String path, String from, String to) throws IOException {
    var file = dir.resolve(path);
    var text = Files.readString(file);
    assertThat(text).as("%s contains the text being edited", path).contains(from);
    Files.writeString(file, text.replace(from, to));
  }

  private boolean current(String id) {
    return store.get(ProjectionScenario.SCOPE, id).orElseThrow().validity().isOpenValidity();
  }

  private void seedRecord(String id, String text) throws IOException {
    store.remember(
        MemoryRecord.create(
            id,
            ProjectionScenario.SCOPE,
            MemoryType.SEMANTIC,
            text,
            Map.of(WriteAuthority.KEY, "HUMAN"),
            NOW.minusSeconds(60)),
        new float[] {0, 0, 1});
    Projection.render(store, ProjectionScenario.SCOPE, dir);
  }

  private ProjectionWriteBack.Caller callerWith(ProjectionPolicy policy) {
    return new ProjectionWriteBack.Caller(
        record -> record,
        record -> {},
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system("test: a caller"),
        () ->
            new ProjectionWriteBack.Snapshot(
                store.records(ProjectionScenario.SCOPE),
                store.journalEntries(ProjectionScenario.SCOPE),
                store.constructionOf(ProjectionScenario.SCOPE),
                policy),
        com.integrallis.memory.api.admission.MemoryGovernor.none());
  }

  private ProjectionWriteBack.Report sync(ProjectionPolicy policy) throws IOException {
    return ProjectionWriteBack.apply(
        store,
        ProjectionScenario.SCOPE,
        dir,
        text -> new float[] {0, 0, 1},
        AdmissionSettings.defaults(),
        NOW,
        WriteAuthority.FILE_EDIT,
        callerWith(policy),
        ProjectionWriteBack.DeletionEvidence.RENDER_STATE);
  }

  /**
   * A capped sync (#135) writes the MEMORY.md and overflow pages the caller's policy renders, a
   * sync after it reads the overflow pages as navigation (no change, nothing admitted), and a sync
   * with the cap off removes them.
   */
  @Test
  void aCappedSyncWritesOverflowPagesAndNeverReadsThemBack() throws IOException {
    var before = store.records(ProjectionScenario.SCOPE).size();
    var capped = sync(ProjectionPolicy.capped(1));
    assertThat(capped.changes()).isEmpty();
    assertThat(dir.resolve("MORE-0.md")).exists();
    assertThat(Files.readString(dir.resolve("MEMORY.md"))).contains("[More memories](MORE-0.md)");

    var again = sync(ProjectionPolicy.capped(1));
    assertThat(again.changes()).as("overflow pages are navigation").isEmpty();
    assertThat(store.records(ProjectionScenario.SCOPE)).hasSize(before);

    var off = sync(ProjectionPolicy.unlimited());
    assertThat(off.changes()).isEmpty();
    assertThat(dir.resolve("MORE-0.md")).doesNotExist();
    assertThat(Files.readString(dir.resolve("MEMORY.md"))).doesNotContain("MORE-0.md");
  }

  /**
   * With the cap off and no render of this directory having written one, a {@code MORE-<n>.md} (or
   * a {@code more-<n>.md}) is a file a memory cannot be named, as before #135: refused and kept,
   * nothing admitted, never deleted as navigation (review of #695).
   */
  @Test
  void withTheCapOffAnOverflowPageNobodyRenderedIsRefusedAndKept() throws IOException {
    var before = store.records(ProjectionScenario.SCOPE).size();
    Files.writeString(dir.resolve("MORE-0.md"), "An agent's notes.\n");
    Files.writeString(dir.resolve("more-1.md"), "More of an agent's notes.\n");

    var report = sync(ProjectionPolicy.unlimited());

    assertThat(report.of(Kind.REFUSED))
        .extracting(ProjectionWriteBack.Change::path)
        .containsExactlyInAnyOrder("MORE-0.md", "more-1.md");
    assertThat(dir.resolve("MORE-0.md")).hasContent("An agent's notes.");
    assertThat(dir.resolve("more-1.md")).exists();
    assertThat(store.records(ProjectionScenario.SCOPE)).hasSize(before);
  }

  /**
   * A caller's write-back (#15 surfaces): each new or edited reading passes the caller's own
   * admission checks, a refusal is that file's REFUSED outcome naming the reason while the other
   * files still apply, and a deletion passes the caller's retirement check.
   */
  @Test
  void theCallersChecksRefuseOneFileAndTheOthersStillApply() throws IOException {
    seedRecord("parking-rule", "Visitors park on level 2.");
    edit("build-before-pr.md", "before opening a pull request", "before opening a PR");
    Files.writeString(dir.resolve("vault-code.md"), "The vault code is secret-1234.\n");
    Files.writeString(dir.resolve("lunch-spot.md"), "Lunch is at the corner cafe.\n");
    var caller =
        new ProjectionWriteBack.Caller(
            record -> {
              if (record.content().contains("secret")) {
                throw new IllegalStateException("the caller's PII policy rejects this memory");
              }
              return record;
            },
            record -> {
              throw new IllegalStateException("read-only for this caller");
            },
            com.integrallis.memory.core.MemoryStore.CandidateAccess.system("test: a caller"),
            () ->
                new ProjectionWriteBack.Snapshot(
                    store.records(ProjectionScenario.SCOPE),
                    store.journalEntries(ProjectionScenario.SCOPE),
                    store.constructionOf(ProjectionScenario.SCOPE),
                    ProjectionPolicy.unlimited()),
            com.integrallis.memory.api.admission.MemoryGovernor.none());
    Files.delete(dir.resolve("parking-rule.md"));

    var report =
        ProjectionWriteBack.apply(
            store,
            ProjectionScenario.SCOPE,
            dir,
            text -> new float[] {0, 0, 1},
            AdmissionSettings.defaults(),
            NOW,
            WriteAuthority.FILE_EDIT,
            caller,
            ProjectionWriteBack.DeletionEvidence.RENDER_STATE);

    assertThat(report.of(Kind.SUPERSEDED))
        .extracting(ProjectionWriteBack.Change::recordId)
        .containsExactly("build-before-pr");
    assertThat(report.of(Kind.CREATED))
        .extracting(ProjectionWriteBack.Change::path)
        .containsExactly("lunch-spot.md");
    assertThat(report.of(Kind.REFUSED))
        .extracting(ProjectionWriteBack.Change::path, ProjectionWriteBack.Change::detail)
        .containsExactlyInAnyOrder(
            org.assertj.core.groups.Tuple.tuple(
                "vault-code.md", "the caller's PII policy rejects this memory"),
            org.assertj.core.groups.Tuple.tuple(
                "parking-rule.md", "read-only for this caller; restored"));
    assertThat(store.get(ProjectionScenario.SCOPE, "vault-code")).isEmpty();
    assertThat(current("parking-rule")).isTrue();
    assertThat(dir.resolve("parking-rule.md")).exists();
  }

  /**
   * A caller sees only its own snapshot: a record outside it is neither written into the directory
   * nor read as deleted because its file is absent.
   */
  @Test
  void aRecordOutsideTheCallersSnapshotIsNeitherRenderedNorRetracted(@TempDir Path fresh)
      throws IOException {
    var hidden = "parking-rule";
    seedRecord(hidden, "Visitors park on level 2.");
    var caller =
        new ProjectionWriteBack.Caller(
            java.util.function.UnaryOperator.identity(),
            record -> {},
            com.integrallis.memory.core.MemoryStore.CandidateAccess.of(
                "test: all but one", record -> !record.id().equals(hidden)),
            () ->
                new ProjectionWriteBack.Snapshot(
                    store.records(ProjectionScenario.SCOPE).stream()
                        .filter(record -> !record.id().equals(hidden))
                        .toList(),
                    java.util.Optional.empty(),
                    store.constructionOf(ProjectionScenario.SCOPE),
                    ProjectionPolicy.unlimited()),
            com.integrallis.memory.api.admission.MemoryGovernor.none());
    var first =
        ProjectionWriteBack.apply(
            store,
            ProjectionScenario.SCOPE,
            fresh,
            text -> new float[] {0, 0, 1},
            AdmissionSettings.defaults(),
            NOW,
            WriteAuthority.FILE_EDIT,
            caller,
            ProjectionWriteBack.DeletionEvidence.RENDER_STATE);
    lines.clear();

    var second =
        ProjectionWriteBack.apply(
            store,
            ProjectionScenario.SCOPE,
            fresh,
            text -> new float[] {0, 0, 1},
            AdmissionSettings.defaults(),
            NOW,
            WriteAuthority.FILE_EDIT,
            caller,
            ProjectionWriteBack.DeletionEvidence.RENDER_STATE);

    assertThat(first.changes()).isEmpty();
    assertThat(fresh.resolve(hidden + ".md")).doesNotExist();
    assertThat(Files.readString(fresh.resolve("index.md"))).doesNotContain(hidden);
    assertThat(second.changes()).isEmpty();
    assertThat(current(hidden)).isTrue();
    assertThat(lines).isEmpty();
  }
}
