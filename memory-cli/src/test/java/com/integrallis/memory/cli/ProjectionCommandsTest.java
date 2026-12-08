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

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;

/**
 * {@code memory sync} (#15, #26) and {@code memory init} (#18) against an embedded store: an edit
 * to a projected file becomes an admission, a watcher syncs without a second command, and {@code
 * init} prepares a repository whose {@code .memory/} a coding agent edits.
 */
class ProjectionCommandsTest {

  @TempDir Path home;

  private Path store() {
    return home.resolve("store");
  }

  private CliRun memory(String... args) {
    var all = new ArrayList<String>(List.of("--store", store().toString()));
    all.addAll(List.of(args));
    return CliRun.in(home, Map.of(), all.toArray(String[]::new));
  }

  private String remember(String text) {
    var run = memory("remember", text, "-o", "json");
    assertThat(run.exit()).as(run.err()).isZero();
    return run.json().get("memory").get("id").asString();
  }

  private JsonNode sync(Path dir) {
    var run = memory("sync", dir.toString(), "-o", "json");
    assertThat(run.exit()).as(run.err()).isZero();
    return run.json();
  }

  private static void edit(Path file, String from, String to) throws Exception {
    var text = Files.readString(file);
    assertThat(text).contains(from);
    Files.writeString(file, text.replace(from, to));
  }

  @Test
  void aFirstSyncRendersAndAnEditedFileSupersedesItsMemory() throws Exception {
    var id = remember("Deploys happen on Tuesdays.");
    var dir = home.resolve("repo/.memory");

    var first = sync(dir);
    edit(dir.resolve(id + ".md"), "on Tuesdays", "on Wednesdays");
    var second = sync(dir);

    assertThat(first.get("kind").asString()).isEqualTo("synced");
    assertThat(first.get("changes")).isEmpty();
    assertThat(second.get("changes").get(0).get("kind").asString()).isEqualTo("SUPERSEDED");
    assertThat(second.get("counts").get("SUPERSEDED").asInt()).isEqualTo(1);
    assertThat(dir.resolve("history/" + id + ".md")).exists();
    var reading = second.get("changes").get(0).get("detail").asString();
    var got = memory("get", reading, "-o", "json");
    assertThat(got.exit()).as(got.err()).isZero();
    assertThat(got.out()).contains("on Wednesdays").contains("FILE_EDIT");
    var log = memory("log", "-o", "json");
    assertThat(log.out()).contains("file:" + id + ".md");
  }

  @Test
  void aMemoryRememberedAfterTheLastSyncIsRenderedNotRetracted() throws Exception {
    remember("Deploys happen on Tuesdays.");
    var dir = home.resolve(".memory");
    sync(dir);
    var later = remember("The standup moved to 9:30.");

    var second = sync(dir);

    assertThat(second.get("changes")).isEmpty();
    assertThat(dir.resolve(later + ".md")).exists();
    var got = memory("get", later, "-o", "json");
    assertThat(got.out()).doesNotContain("RETRACTED");
  }

  @Test
  void aDeletedFileRetiresItsMemoryAndANewFileIsANewMemory() throws Exception {
    var id = remember("Deploys happen on Tuesdays.");
    var dir = home.resolve(".memory");
    sync(dir);
    Files.delete(dir.resolve(id + ".md"));
    Files.writeString(dir.resolve("lunch-spot.md"), "Lunch is at the corner cafe.\n");

    var second = sync(dir);

    assertThat(second.get("counts").get("RETRACTED").asInt()).isEqualTo(1);
    assertThat(second.get("counts").get("CREATED").asInt()).isEqualTo(1);
    assertThat(dir.resolve("history/" + id + ".md")).exists();
    assertThat(memory("get", "lunch-spot", "-o", "json").out()).contains("corner cafe");
  }

  @Test
  void aDirectoryHoldingFilesAProjectionDoesNotWriteIsAConflict() throws Exception {
    var dir = home.resolve("notes");
    Files.createDirectories(dir);
    Files.writeString(dir.resolve("README.txt"), "not a projection");

    var run = memory("sync", dir.toString(), "-o", "json");

    assertThat(run.exit()).isEqualTo(ExitCode.CONFLICT.code());
  }

  @Test
  void watchSyncsAnEditWithoutASecondCommandAndStopsWhenInterrupted() throws Exception {
    var id = remember("Deploys happen on Tuesdays.");
    var dir = home.resolve(".memory");
    var out = new ByteArrayOutputStream();
    var err = new ByteArrayOutputStream();
    var exit = new AtomicInteger(-1);
    var watcher =
        new Thread(
            () -> {
              try (var o = new PrintStream(out, true, StandardCharsets.UTF_8);
                  var e = new PrintStream(err, true, StandardCharsets.UTF_8)) {
                exit.set(
                    MemoryCli.run(
                        new CliEnvironment(
                            Map.of("MEMORY_HOME", home.toString()),
                            home,
                            "jordan",
                            o,
                            e,
                            CliRun.STUB_EMBEDDER),
                        "--store",
                        store().toString(),
                        "sync",
                        dir.toString(),
                        "--watch",
                        "--interval",
                        "50",
                        "-o",
                        "ndjson"));
              }
            });
    watcher.start();
    try {
      // The first sync's document is printed once the watcher has taken the directory's state.
      awaitTrue(() -> out.toString(StandardCharsets.UTF_8).contains("\"synced\""));
      edit(dir.resolve(id + ".md"), "on Tuesdays", "on Wednesdays");
      awaitTrue(() -> out.toString(StandardCharsets.UTF_8).contains("SUPERSEDED"));
    } finally {
      watcher.interrupt();
      watcher.join(Duration.ofSeconds(30));
    }

    assertThat(watcher.isAlive()).isFalse();
    assertThat(exit.get()).as(err.toString(StandardCharsets.UTF_8)).isZero();
    assertThat(dir.resolve("history/" + id + ".md")).exists();
    assertThat(out.toString(StandardCharsets.UTF_8)).contains("sync-stopped");
  }

  /**
   * Review of #606: a file outside the format (an editor's {@code 4913} probe, a backup) fails the
   * sync it is present for, which is reported on stderr, and the watcher keeps running: once the
   * file is gone the pending edit is synced.
   */
  @Test
  void watchReportsAFailedSyncAndKeepsWatching() throws Exception {
    var id = remember("Deploys happen on Tuesdays.");
    var dir = home.resolve(".memory");
    var out = new ByteArrayOutputStream();
    var err = new ByteArrayOutputStream();
    var exit = new AtomicInteger(-1);
    var watcher =
        new Thread(
            () -> {
              try (var o = new PrintStream(out, true, StandardCharsets.UTF_8);
                  var e = new PrintStream(err, true, StandardCharsets.UTF_8)) {
                exit.set(
                    MemoryCli.run(
                        new CliEnvironment(
                            Map.of("MEMORY_HOME", home.toString()),
                            home,
                            "jordan",
                            o,
                            e,
                            CliRun.STUB_EMBEDDER),
                        "--store",
                        store().toString(),
                        "sync",
                        dir.toString(),
                        "--watch",
                        "--interval",
                        "50",
                        "-o",
                        "ndjson"));
              }
            });
    watcher.start();
    try {
      awaitTrue(() -> out.toString(StandardCharsets.UTF_8).contains("\"synced\""));
      Files.writeString(dir.resolve("4913"), "vim's write probe");
      awaitTrue(() -> err.toString(StandardCharsets.UTF_8).contains("4913"));
      assertThat(watcher.isAlive()).isTrue();
      edit(dir.resolve(id + ".md"), "on Tuesdays", "on Wednesdays");
      Files.delete(dir.resolve("4913"));
      awaitTrue(() -> out.toString(StandardCharsets.UTF_8).contains("SUPERSEDED"));
    } finally {
      watcher.interrupt();
      watcher.join(Duration.ofSeconds(30));
    }

    assertThat(exit.get()).as(err.toString(StandardCharsets.UTF_8)).isZero();
  }

  /**
   * Review round 2 of #606: an unreadable file ({@code chmod 000}) fails the sync it is present
   * for, reported on stderr, and the watcher keeps running.
   */
  @Test
  void watchSurvivesAnUnreadableFile() throws Exception {
    var id = remember("Deploys happen on Tuesdays.");
    var dir = home.resolve(".memory");
    var out = new ByteArrayOutputStream();
    var err = new ByteArrayOutputStream();
    var exit = new AtomicInteger(-1);
    var watcher =
        new Thread(
            () -> {
              try (var o = new PrintStream(out, true, StandardCharsets.UTF_8);
                  var e = new PrintStream(err, true, StandardCharsets.UTF_8)) {
                exit.set(
                    MemoryCli.run(
                        new CliEnvironment(
                            Map.of("MEMORY_HOME", home.toString()),
                            home,
                            "jordan",
                            o,
                            e,
                            CliRun.STUB_EMBEDDER),
                        "--store",
                        store().toString(),
                        "sync",
                        dir.toString(),
                        "--watch",
                        "--interval",
                        "50",
                        "-o",
                        "ndjson"));
              }
            });
    watcher.start();
    var locked = dir.resolve("locked.md");
    try {
      awaitTrue(() -> out.toString(StandardCharsets.UTF_8).contains("\"synced\""));
      Files.writeString(locked, "---\ntype: \"semantic\"\n---\nLocked.\n");
      Files.setPosixFilePermissions(locked, java.util.Set.of());
      awaitTrue(() -> err.toString(StandardCharsets.UTF_8).contains("locked.md"));
      assertThat(watcher.isAlive()).isTrue();
      Files.setPosixFilePermissions(
          locked, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
      Files.delete(locked);
      edit(dir.resolve(id + ".md"), "on Tuesdays", "on Wednesdays");
      awaitTrue(() -> out.toString(StandardCharsets.UTF_8).contains("SUPERSEDED"));
    } finally {
      watcher.interrupt();
      watcher.join(Duration.ofSeconds(30));
      if (Files.exists(locked)) {
        Files.setPosixFilePermissions(
            locked, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
      }
    }

    assertThat(exit.get()).as(err.toString(StandardCharsets.UTF_8)).isZero();
  }

  /** #623: a retraction names what it rests on, the file this machine's last sync wrote. */
  @Test
  void aRetractionSaysItRestsOnTheLastLocalRender() throws Exception {
    var id = remember("Deploys happen on Tuesdays.");
    var dir = home.resolve(".memory");
    sync(dir);
    Files.delete(dir.resolve(id + ".md"));

    var run = memory("sync", dir.toString());

    assertThat(run.exit()).as(run.err()).isZero();
    assertThat(run.out())
        .contains("RETRACTED")
        .contains("written by the last local render and listed in index.md, file missing");
  }

  /**
   * #623: a committed index.md line naming a memory this machine never rendered retracts nothing,
   * and a fresh clone (no git-ignored state file) counts no deletion until its first sync.
   */
  @Test
  void aCommittedIndexLineAndAFreshCloneRetractNothing() throws Exception {
    var id = remember("Deploys happen on Tuesdays.");
    var dir = home.resolve(".memory");
    sync(dir);
    var later = remember("The standup moved to 9:30.");
    var index = dir.resolve("index.md");
    Files.writeString(index, Files.readString(index) + "- [x](" + later + ".md) - committed\n");

    var forged = sync(dir);

    assertThat(forged.get("changes")).isEmpty();
    assertThat(memory("get", later, "-o", "json").out()).doesNotContain("RETRACTED");

    Files.delete(dir.resolve(".~memory-rendered"));
    Files.delete(dir.resolve(id + ".md"));
    var clone = sync(dir);

    assertThat(clone.get("changes")).isEmpty();
    assertThat(dir.resolve(id + ".md")).exists();
    assertThat(dir.resolve(".~memory-rendered")).exists();
  }

  /**
   * #623: the mass-retraction bound is the server's; an embedded sync retracts every file this
   * machine's last sync wrote and the user deleted, however many, with or without the flag.
   */
  @Test
  void anEmbeddedSyncHasNoMassRetractionBound() throws Exception {
    var ids = new ArrayList<String>();
    for (var text :
        List.of(
            "Deploys happen on Tuesdays.",
            "The standup moved to 9:30.",
            "Lunch is at the corner cafe.",
            "The build uses Gradle 9.",
            "Jordan prefers phone calls.",
            "The March invoice total is 42.50.",
            "Staging runs on two nodes.",
            "Backups are kept for thirty days.",
            "The office closes at six on Fridays.",
            "Code review needs two approvals.",
            "The VPN certificate expires in June.")) {
      ids.add(remember(text));
    }
    var dir = home.resolve(".memory");
    sync(dir);
    for (var id : ids) {
      Files.delete(dir.resolve(id + ".md"));
    }

    var second = sync(dir);

    assertThat(second.get("counts").get("RETRACTED").asInt()).isEqualTo(11);
  }

  private interface Check {
    boolean holds() throws Exception;
  }

  private static void awaitTrue(Check check) throws Exception {
    var deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
    while (!check.holds()) {
      assertThat(System.nanoTime()).as("waited 30 s").isLessThan(deadline);
      Thread.sleep(20);
    }
  }

  // ---------------------------------------------------------------- init (#18)

  @Test
  void initPreparesTheRepositoryAndASecondRunChangesNothing() throws Exception {
    var repo = home.resolve("repo");
    Files.createDirectories(repo);
    Files.writeString(repo.resolve(".gitignore"), "build/\n");

    var first = CliRun.in(home, "init", "--repo", repo.toString(), "-o", "json");
    var second = CliRun.in(home, "init", "--repo", repo.toString(), "-o", "json");

    assertThat(first.exit()).as(first.err()).isZero();
    assertThat(first.json().get("kind").asString()).isEqualTo("initialized");
    assertThat(first.json().get("created").toString()).contains(".memory/").contains("AGENTS.md");
    assertThat(first.json().get("updated").toString()).contains(".gitignore");
    assertThat(repo.resolve(".memory")).isDirectory();
    assertThat(Files.readString(repo.resolve(".gitignore")))
        .startsWith("build/\n")
        .contains(".memory/**/.*.~memory-*.tmp")
        .contains(".memory/.~memory-rendered");
    assertThat(first.json().get("gitignoreRenderState").asString())
        .isEqualTo(".memory/.~memory-rendered");
    assertThat(Files.readString(repo.resolve("AGENTS.md")))
        .contains(com.integrallis.memory.core.projection.RepositoryMode.BEGIN)
        .contains("`.memory/`");
    assertThat(second.exit()).isZero();
    assertThat(second.json().get("created")).isEmpty();
    assertThat(second.json().get("updated")).isEmpty();
  }

  @Test
  void anInitializedRepositorysEditsLandAsAdmissions() throws Exception {
    var repo = home.resolve("repo");
    Files.createDirectories(repo);
    assertThat(CliRun.in(home, "init", "--repo", repo.toString()).exit()).isZero();
    var dir = repo.resolve(".memory");
    sync(dir);
    Files.writeString(dir.resolve("build-tool.md"), "The build uses Gradle 9.\n");

    var second = sync(dir);

    assertThat(second.get("changes").get(0).get("kind").asString()).isEqualTo("CREATED");
    assertThat(memory("get", "build-tool", "-o", "json").out())
        .contains("Gradle 9")
        .contains("FILE_EDIT");
  }

  /** Review round 3 of #606: init never writes through a committed AGENTS.md link. */
  @Test
  void initRefusesALinkedAgentsMdWithExitFourAndWritesNothing() throws Exception {
    var repo = Files.createDirectories(home.resolve("repo"));
    var bashrc = Files.writeString(home.resolve("bashrc"), "export X=1\n");
    Files.createSymbolicLink(repo.resolve("AGENTS.md"), bashrc);

    var run = CliRun.in(home, "init", "--repo", repo.toString());

    assertThat(run.exit()).isEqualTo(ExitCode.CONFLICT.code());
    assertThat(run.err()).contains("AGENTS.md");
    assertThat(Files.readString(bashrc)).isEqualTo("export X=1\n");
    assertThat(repo.resolve(".gitignore")).doesNotExist();
    assertThat(repo.resolve(".memory")).doesNotExist();
  }

  @Test
  void initRefusesADirectoryOutsideTheRepository() {
    var run = CliRun.in(home, "init", "--repo", home.toString(), "--dir", "../elsewhere");

    assertThat(run.exit()).isEqualTo(ExitCode.USAGE.code());
    assertThat(home.resolveSibling("elsewhere")).doesNotExist();
  }
}
