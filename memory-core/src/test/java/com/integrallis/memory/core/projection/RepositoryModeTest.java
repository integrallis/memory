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
import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.core.projection.ProjectionWriteBack.Kind;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** #18: a projection inside a code repository, prepared by {@code init} and edited by an agent. */
class RepositoryModeTest {

  private static final Instant NOW = Instant.parse("2026-05-01T12:00:00Z");

  @TempDir Path repo;

  @Test
  void initPreparesTheDirectoryGitignoreAndAgentsBlockAndIsIdempotent() throws IOException {
    var first = RepositoryMode.init(repo, RepositoryMode.DEFAULT_DIR);

    assertThat(first.created()).containsExactly(".memory/", ".gitignore", "AGENTS.md");
    assertThat(repo.resolve(".memory")).isEmptyDirectory();
    assertThat(repo.resolve(".gitignore"))
        .hasContent(".memory/**/.*.~memory-*.tmp\n.memory/.~memory-rendered");
    assertThat(repo.resolve("AGENTS.md"))
        .content()
        .startsWith(RepositoryMode.BEGIN)
        .contains("`.memory/MEMORY.md`")
        .endsWith(RepositoryMode.END + "\n");

    var second = RepositoryMode.init(repo, RepositoryMode.DEFAULT_DIR);

    assertThat(second.created()).isEmpty();
    assertThat(second.updated()).isEmpty();
    assertThat(second.unchanged()).containsExactly(".memory/", ".gitignore", "AGENTS.md");
  }

  @Test
  void initKeepsWhatTheRepositoryAlreadySaysAndReplacesOnlyItsOwnBlock() throws IOException {
    Files.writeString(repo.resolve(".gitignore"), "build/");
    Files.writeString(
        repo.resolve("AGENTS.md"),
        "# Agents\n\nRun the tests before pushing.\n\n"
            + RepositoryMode.BEGIN
            + "\nan old block\n"
            + RepositoryMode.END
            + "\n\n## Style\n\nTwo spaces.\n");

    var report = RepositoryMode.init(repo, "notes/memory");

    assertThat(report.updated()).containsExactly(".gitignore", "AGENTS.md");
    assertThat(repo.resolve(".gitignore"))
        .hasContent("build/\nnotes/memory/**/.*.~memory-*.tmp\nnotes/memory/.~memory-rendered");
    var agents = Files.readString(repo.resolve("AGENTS.md"));
    assertThat(agents)
        .startsWith("# Agents\n\nRun the tests before pushing.\n\n" + RepositoryMode.BEGIN)
        .contains("`notes/memory/MEMORY.md`")
        .doesNotContain("an old block")
        .endsWith(RepositoryMode.END + "\n\n## Style\n\nTwo spaces.\n");
    assertThat(agents.split(java.util.regex.Pattern.quote(RepositoryMode.BEGIN), -1)).hasSize(2);
  }

  @Test
  void aDirectoryOutsideTheRepositoryIsRefused() {
    for (var bad : List.of("../elsewhere", "/tmp/x", "a/../../b", "")) {
      assertThatThrownBy(() -> RepositoryMode.init(repo, bad))
          .as(bad)
          .isInstanceOf(IllegalArgumentException.class);
    }
  }

  @Test
  void theSpecQuotesTheGeneratedInstructionsVerbatim() throws IOException {
    var spec = Files.readString(Path.of("..", "docs", "projection-format.md"));

    assertThat(spec).contains(RepositoryMode.agentInstructions(RepositoryMode.DEFAULT_DIR));
    assertThat(spec).contains(RepositoryMode.gitignoreLine(RepositoryMode.DEFAULT_DIR));
    assertThat(spec).contains(RepositoryMode.renderStateGitignoreLine(RepositoryMode.DEFAULT_DIR));
  }

  @Test
  void aCodingAgentSessionGrepsReadsAndEditsAndEveryEditIsAnAdmission() throws IOException {
    RepositoryMode.init(repo, RepositoryMode.DEFAULT_DIR);
    var dir = repo.resolve(".memory");
    var lines = new ArrayList<AdmissionJournal.Entry>();
    try (var store = ProjectionScenario.seed(lines)) {
      // The first sync of an empty directory renders; it reads nothing as an edit.
      var first = sync(store, dir);
      assertThat(first.changes()).isEmpty();
      assertThat(dir.resolve("MEMORY.md")).exists();

      // The agent greps for what it wants, reads it, and edits the body.
      var hit = grep(dir, "phone calls").stream().filter(p -> !p.endsWith("MEMORY.md")).toList();
      assertThat(hit)
          .extracting(p -> dir.relativize(p).toString())
          .contains("contact-preference-2.md");
      var file = dir.resolve("contact-preference-2.md");
      Files.writeString(file, Files.readString(file).replace("phone calls", "video calls"));
      // It adds a new memory and retires one.
      Files.writeString(dir.resolve("ci_flake.md"), "The billing tests flake on Mondays.\n");
      Files.delete(dir.resolve("build-before-pr.md"));

      var report = sync(store, dir);

      assertThat(report.of(Kind.SUPERSEDED)).hasSize(1);
      assertThat(report.of(Kind.CREATED)).hasSize(1);
      assertThat(report.of(Kind.RETRACTED)).hasSize(1);
      assertThat(store.records(ProjectionScenario.SCOPE))
          .filteredOn(r -> r.validity().isOpenValidity())
          .extracting(r -> r.metadata().get(WriteAuthority.KEY))
          .contains("FILE_EDIT");
      assertThat(lines)
          .filteredOn(l -> l.outcome() == AdmissionJournal.Outcome.RETIRED)
          .extracting(AdmissionJournal.Entry::detail)
          .anyMatch(d -> d.contains("file:contact-preference-2.md"))
          .anyMatch(d -> d.contains("file:build-before-pr.md"));
      assertThat(grep(dir, "video calls")).isNotEmpty();
    }
  }

  private static ProjectionWriteBack.Report sync(
      com.integrallis.memory.core.MemoryStore store, Path dir) throws IOException {
    return ProjectionWriteBack.apply(
        store,
        ProjectionScenario.SCOPE,
        dir,
        text -> new float[] {0, 0, 1},
        AdmissionSettings.defaults(),
        NOW,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));
  }

  private static List<Path> grep(Path dir, String text) throws IOException {
    try (Stream<Path> walk = Files.walk(dir)) {
      var out = new ArrayList<Path>();
      for (var file : walk.filter(Files::isRegularFile).toList()) {
        if (Files.readString(file).contains(text)) {
          out.add(file);
        }
      }
      return out;
    }
  }

  /**
   * Review round 3 of #606: {@code memory init} never writes through a link committed at {@code
   * AGENTS.md} or {@code .gitignore}: it refuses, naming the file, and the target is untouched.
   */
  @Test
  void initRefusesALinkAtAgentsMdOrGitignore(@TempDir Path outside) throws IOException {
    for (var name : List.of("AGENTS.md", ".gitignore")) {
      var target = Files.writeString(outside.resolve(name + "-target"), "export X=1\n");
      var link = repo.resolve(name);
      Files.createSymbolicLink(link, target);

      assertThatThrownBy(() -> RepositoryMode.init(repo, ".memory"))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining(name);

      assertThat(Files.readString(target)).isEqualTo("export X=1\n");
      assertThat(Files.isSymbolicLink(link)).isTrue();
      Files.delete(link);
    }
  }

  @Test
  void initRefusesAHardLinkedAgentsMd(@TempDir Path outside) throws IOException {
    var target = Files.writeString(outside.resolve("bashrc"), "export X=1\n");
    Files.createLink(repo.resolve("AGENTS.md"), target);

    assertThatThrownBy(() -> RepositoryMode.init(repo, ".memory"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("AGENTS.md");

    assertThat(Files.readString(target)).isEqualTo("export X=1\n");
  }

  @Test
  void initKeepsTheModeOfTheFilesItUpdates() throws IOException {
    org.junit.jupiter.api.Assumptions.assumeTrue(
        repo.getFileSystem().supportedFileAttributeViews().contains("posix"));
    var agents = Files.writeString(repo.resolve("AGENTS.md"), "# Agents\n");
    var mode = java.nio.file.attribute.PosixFilePermissions.fromString("rw-------");
    Files.setPosixFilePermissions(agents, mode);

    RepositoryMode.init(repo, ".memory");

    assertThat(Files.readString(agents)).contains(RepositoryMode.BEGIN);
    assertThat(Files.getPosixFilePermissions(agents)).isEqualTo(mode);
  }
}
