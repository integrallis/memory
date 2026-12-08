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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.admission.AdmissionJournal;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.core.okf.OkfValidator;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * #14: {@link Projection} renders the scenario's store to the #13 fixture byte for byte, renders it
 * again without writing anything, keeps closed readings under {@code history/} only, and leaves no
 * trace of an erased subject.
 */
class ProjectionRenderTest {

  @TempDir Path dir;
  private final List<AdmissionJournal.Entry> lines = new ArrayList<>();
  private MemoryStore store;

  @BeforeEach
  void setUp() {
    store = ProjectionScenario.seed(lines);
  }

  @AfterEach
  void tearDown() {
    store.close();
  }

  @Test
  void theRenderedTreeIsTheSpecFixtureByteForByte() throws IOException {
    var report = Projection.render(store, ProjectionScenario.SCOPE, dir);

    var rendered = tree(dir);
    // The local render state (#623) is beside the format, not part of it: hidden and git-ignored.
    var state = rendered.remove(RenderState.FILE);
    var fixture = tree(ProjectionFormatTest.FIXTURE);
    assertThat(rendered).containsExactlyEntriesOf(fixture);
    assertThat(RenderState.read(dir)).contains(RenderState.recordFiles(fixture.keySet()));
    assertThat(state).startsWith("#");
    assertThat(report.current()).isEqualTo(3);
    assertThat(report.closed()).isEqualTo(3);
    assertThat(report.journalLines()).isEqualTo(9);
    assertThat(report.journalReadable()).isTrue();
    assertThat(report.removed()).isEmpty();
  }

  @Test
  void anAuthoredStatusRendersAsOkfStatusUntilTheReadingCloses() {
    var t0 = Instant.parse("2026-03-01T09:00:00Z");
    var draft =
        MemoryRecord.create(
            "runbook-draft",
            ProjectionScenario.SCOPE,
            MemoryType.PROCEDURAL,
            "Promote the replica.",
            Map.of("authority", "HUMAN", "status", "draft", "stale_after", "2026-06-01"),
            t0);
    var closed =
        draft.withValidity(
            draft
                .validity()
                .invalidate(
                    com.integrallis.memory.api.temporal.InvalidationClaim.of(
                        Instant.parse("2026-06-01T00:00:00Z"),
                        com.integrallis.memory.api.temporal.InvalidationReason.STALE,
                        "maintenance",
                        Instant.parse("2026-06-02T00:00:00Z"))));

    var open =
        Projection.renderTree(List.of(draft), Optional.empty(), ProjectionPolicy.unlimited())
            .get("runbook-draft.md");
    var stale =
        Projection.renderTree(List.of(closed), Optional.empty(), ProjectionPolicy.unlimited())
            .get("history/runbook-draft.md");

    assertThat(open).contains("\nstatus: \"draft\"\n");
    assertThat(stale).contains("\nstatus: \"deprecated\"\n").contains("reason: \"STALE\"");
    // The authored values stay in memory.metadata, where the hash is recomputed from; the date is
    // not promoted to a top-level OKF key in a live projection (docs/projection-format.md).
    for (var file : List.of(open, stale)) {
      assertThat(file)
          .contains("  \"status\": \"draft\"\n")
          .contains("  \"stale_after\": \"2026-06-01\"\n")
          .doesNotContain("\nstale_after:");
    }
  }

  @Test
  void aSecondRenderOfTheSameStateWritesNothing() throws IOException {
    Projection.render(store, ProjectionScenario.SCOPE, dir);
    var first = tree(dir);

    var again = Projection.render(store, ProjectionScenario.SCOPE, dir);

    assertThat(again.written()).isEmpty();
    assertThat(again.removed()).isEmpty();
    assertThat(tree(dir)).containsExactlyEntriesOf(first);
  }

  @Test
  void aSupersededRecordIsUnderHistoryWithItsIntervalAndReasonAndNowhereElse() throws IOException {
    Projection.render(store, ProjectionScenario.SCOPE, dir);
    var files = tree(dir);
    var closedContent = "Jordan prefers email for project updates.";

    var file = files.get("history/contact-preference-1.md");
    assertThat(file)
        .contains("memory.validFrom: \"2026-03-01T09:00:00Z\"")
        .contains("memory.validTo: \"2026-04-01T09:00:00Z\"")
        .contains("reason: \"SUPERSEDED\"")
        .contains("status: \"deprecated\"");
    assertThat(files).doesNotContainKey("contact-preference-1.md");
    files.forEach(
        (path, text) -> {
          if (!path.startsWith("history/")) {
            assertThat(text).as(path).doesNotContain(closedContent);
          }
        });
  }

  @Test
  void aReRenderMovesANewlyClosedRecordAndRemovesItsOldFile() throws IOException {
    Projection.render(store, ProjectionScenario.SCOPE, dir);
    store.invalidate(
        ProjectionScenario.SCOPE,
        "build-before-pr",
        com.integrallis.memory.api.temporal.InvalidationClaim.of(
            Instant.parse("2026-05-01T00:00:00Z"),
            com.integrallis.memory.api.temporal.InvalidationReason.RETRACTED,
            "riley",
            Instant.parse("2026-05-01T00:00:00Z")));

    var report = Projection.render(store, ProjectionScenario.SCOPE, dir);

    assertThat(report.removed()).containsExactly("build-before-pr.md");
    assertThat(report.written()).contains("history/build-before-pr.md", "MEMORY.md", "log.md");
    assertThat(dir.resolve("build-before-pr.md")).doesNotExist();
    assertThat(dir.resolve("history/build-before-pr.md")).exists();
    assertThat(OkfValidator.validate(dir, java.time.Instant.now()).cleanUnderStrictAndDrift())
        .isTrue();
  }

  @Test
  void anErasedSubjectAppearsNowhereInTheReRenderedTree() throws IOException {
    Projection.render(store, ProjectionScenario.SCOPE, dir);
    assertThat(String.join("\n", tree(dir).values()).toLowerCase(Locale.ROOT)).contains("jordan");

    var certificate =
        store.erase(
            ProjectionScenario.SCOPE,
            "request-77",
            Instant.parse("2026-06-01T00:00:00Z"),
            "dpo",
            true);
    assertThat(certificate.complete()).isTrue();
    var report = Projection.render(store, ProjectionScenario.SCOPE, dir);

    var everything = String.join("\n", tree(dir).values()).toLowerCase(Locale.ROOT);
    var names = String.join("\n", tree(dir).keySet()).toLowerCase(Locale.ROOT);
    assertThat(everything).doesNotContain("jordan").doesNotContain("prefers");
    assertThat(names).doesNotContain("jordan").doesNotContain("contact-preference");
    assertThat(report.current()).isZero();
    assertThat(report.closed()).isZero();
    assertThat(report.removed()).hasSize(6);
    assertThat(tree(dir).get("log.md"))
        .contains("EXCISED request-77")
        .contains("erased 6 memories");
    assertThat(OkfValidator.validate(dir, java.time.Instant.now()).cleanUnderStrictAndDrift())
        .isTrue();
  }

  @Test
  void anUnreadableJournalIsSaidInTheLogNotRenderedAsSilence() {
    var tree = Projection.renderTree(List.of(), Optional.empty(), ProjectionPolicy.unlimited());

    assertThat(tree.get("log.md"))
        .isEqualTo("# Journal\n\nNo journal was readable when this projection was rendered.\n");
  }

  @Test
  void aDirectoryThatIsNotAProjectionIsRefused() throws IOException {
    Files.writeString(dir.resolve("notes.md"), "mine");

    assertThatThrownBy(() -> Projection.render(store, ProjectionScenario.SCOPE, dir))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("refusing");
    assertThat(dir.resolve("notes.md")).hasContent("mine");
  }

  @Test
  void aStrangerFileInsideAProjectionIsRefusedAndNothingIsDeleted() throws IOException {
    Projection.render(store, ProjectionScenario.SCOPE, dir);
    Files.writeString(dir.resolve("history/notes.txt"), "mine");

    assertThatThrownBy(() -> Projection.render(store, ProjectionScenario.SCOPE, dir))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("history/notes.txt");
    assertThat(tree(dir)).containsKey("MEMORY.md");
  }

  @Test
  void idsThatAreUnsafeOrReservedAsFileNamesAreHashed() {
    assertThat(Projection.fileStem("build-before-pr")).isEqualTo("build-before-pr");
    assertThat(Projection.fileStem("Memory")).startsWith("m-").hasSize(18);
    assertThat(Projection.fileStem("index")).startsWith("m-");
    assertThat(Projection.fileStem("m-123")).startsWith("m-").isNotEqualTo("m-123");
    assertThat(Projection.fileStem("a/b")).startsWith("m-");
    assertThat(Projection.fileStem("UPPER")).isNotEqualTo(Projection.fileStem("upper"));

    var record =
        MemoryRecord.create(
            "../escape",
            ProjectionScenario.SCOPE,
            MemoryType.SEMANTIC,
            "x",
            Map.of(),
            Instant.EPOCH);
    var tree =
        Projection.renderTree(
            List.of(record), Optional.of(List.of()), ProjectionPolicy.unlimited());
    assertThat(tree.keySet()).noneMatch(path -> path.contains(".."));
    assertThat(tree).containsKey(Projection.fileStem("../escape") + ".md");
  }

  @Test
  void theDescriptionRuleTruncatesAndNamesEmptyContent() {
    assertThat(Projection.description("  first   line \nsecond")).isEqualTo("first line");
    assertThat(Projection.description(" \n ")).isEqualTo("(empty)");
    var long1 = "x".repeat(200);
    assertThat(Projection.description(long1)).hasSize(150).endsWith("…");
    assertThat(Projection.description("y".repeat(150))).hasSize(150).doesNotEndWith("…");
  }

  private static TreeMap<String, String> tree(Path root) throws IOException {
    var out = new TreeMap<String, String>();
    try (Stream<Path> walk = Files.walk(root)) {
      for (var file : walk.filter(Files::isRegularFile).toList()) {
        out.put(
            root.relativize(file).toString().replace('\\', '/'),
            Files.readString(file, StandardCharsets.UTF_8));
      }
    }
    return out;
  }
}
