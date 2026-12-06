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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Review of #606: the remote side of {@code memory sync} on a directory someone else can change.
 * Links are never read, written through or followed; files outside the format are refused for a
 * sync and ignored by the watcher; a file changed since it was sent is left for the next sync.
 */
class ProjectionFilesTest {

  @TempDir Path root;

  private Path projection() throws Exception {
    var dir = Files.createDirectories(root.resolve("p"));
    Files.createDirectories(dir.resolve("history"));
    Files.writeString(dir.resolve("index.md"), "index");
    Files.writeString(dir.resolve("a-note.md"), "note");
    return dir;
  }

  @Test
  void aSymlinkIsRefusedNamingItAndItsTargetIsNeverRead() throws Exception {
    var dir = projection();
    var secret = Files.writeString(root.resolve("credentials"), "aws_secret_access_key = abc\n");
    Files.createSymbolicLink(dir.resolve("creds.md"), secret);

    assertThatThrownBy(() -> ProjectionFiles.read(dir))
        .isInstanceOf(CliException.class)
        .hasMessageContaining("creds.md")
        .hasMessageContaining("symbolic link");
  }

  @Test
  void mirrorNeverWritesThroughASymlinkedHistory() throws Exception {
    var dir = Files.createDirectories(root.resolve("p"));
    var outside = Files.createDirectories(root.resolve("outside"));
    Files.createSymbolicLink(dir.resolve("history"), outside);
    var answer = new TreeMap<String, String>();
    answer.put("index.md", "x");
    answer.put("history/old.md", "OLD\n");

    assertThatThrownBy(() -> ProjectionFiles.mirror(dir, answer, new TreeMap<>()))
        .isInstanceOf(CliException.class)
        .hasMessageContaining("history");
    try (var written = Files.list(outside)) {
      assertThat(written.toList()).isEmpty();
    }
  }

  @Test
  void mirrorNeverWritesThroughAFileSymlink() throws Exception {
    var dir = projection();
    var victim = Files.writeString(root.resolve("victim.txt"), "VICTIM\n");
    Files.delete(dir.resolve("a-note.md"));
    Files.createSymbolicLink(dir.resolve("a-note.md"), victim);
    var answer = new TreeMap<String, String>();
    answer.put("index.md", "index");
    answer.put("a-note.md", "SERVER CONTENT\n");

    ProjectionFiles.mirror(dir, answer, new TreeMap<>());

    assertThat(Files.readString(victim)).isEqualTo("VICTIM\n");
    assertThat(Files.isSymbolicLink(dir.resolve("a-note.md"))).isTrue();
  }

  @Test
  void mirrorLeavesAFileChangedSinceItWasSentForTheNextSync() throws Exception {
    var dir = projection();
    var sent = ProjectionFiles.read(dir);
    // An agent edits one file and adds another while the request is in flight.
    Files.writeString(dir.resolve("a-note.md"), "edited mid-sync");
    Files.writeString(dir.resolve("late.md"), "added mid-sync");
    var answer = new TreeMap<String, String>();
    answer.put("index.md", "new index");
    answer.put("a-note.md", "server render");

    ProjectionFiles.mirror(dir, answer, sent);

    assertThat(Files.readString(dir.resolve("a-note.md"))).isEqualTo("edited mid-sync");
    assertThat(Files.readString(dir.resolve("late.md"))).isEqualTo("added mid-sync");
    assertThat(Files.readString(dir.resolve("index.md"))).isEqualTo("new index");
  }

  @Test
  void hiddenFilesAreIgnoredAndStrayFilesRefuseASyncButNotTheWatchersState() throws Exception {
    var dir = projection();
    Files.writeString(dir.resolve(".DS_Store"), "finder");
    assertThat(ProjectionFiles.read(dir)).containsOnlyKeys("index.md", "a-note.md");

    var before = ProjectionFiles.state(dir);
    for (var stray : new String[] {"a-note.md~", "4913"}) {
      Files.writeString(dir.resolve(stray), "x");
      assertThatThrownBy(() -> ProjectionFiles.read(dir)).hasMessageContaining(stray);
      assertThat(ProjectionFiles.state(dir)).isNotEqualTo(before);
      Files.delete(dir.resolve(stray));
    }
    assertThat(ProjectionFiles.state(dir)).isEqualTo(before);
  }

  // ---------------------------------------------------------------- review round 2 (#606)

  @Test
  void mirrorNeverWritesThroughAPlantedTemporaryFileLink() throws Exception {
    var dir = projection();
    var victim = Files.writeString(root.resolve("victim.txt"), "VICTIM\n");
    Files.createSymbolicLink(dir.resolve(".a-note.md.tmp"), victim);
    var sent = ProjectionFiles.read(dir);
    var answer = new TreeMap<String, String>();
    answer.put("index.md", "index");
    answer.put("a-note.md", "server render\n");

    ProjectionFiles.mirror(dir, answer, sent);

    assertThat(Files.readString(victim)).isEqualTo("VICTIM\n");
    assertThat(Files.isSymbolicLink(dir.resolve("a-note.md"))).isFalse();
    assertThat(Files.readString(dir.resolve("a-note.md"))).isEqualTo("server render\n");
  }

  @Test
  void aHardLinkedFileIsRefusedNamingIt() throws Exception {
    var dir = projection();
    var secret = Files.writeString(root.resolve("secrets.txt"), "db_password = hunter2\n");
    Files.createLink(dir.resolve("creds.md"), secret);

    assertThatThrownBy(() -> ProjectionFiles.read(dir))
        .isInstanceOf(CliException.class)
        .hasMessageContaining("creds.md")
        .hasMessageContaining("hard link");
  }

  @Test
  void anUnreadableFileRefusesASyncButNotTheWatchersState() throws Exception {
    var dir = projection();
    var locked = Files.writeString(dir.resolve("locked.md"), "locked");
    Files.setPosixFilePermissions(locked, java.util.Set.of());
    try {
      var state = ProjectionFiles.state(dir);
      assertThat(state).isNotBlank();
      assertThatThrownBy(() -> ProjectionFiles.read(dir))
          .isInstanceOf(CliException.class)
          .hasMessageContaining("locked.md");
    } finally {
      Files.setPosixFilePermissions(
          locked, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
    }
  }

  /**
   * Files vanishing while the watcher walks the directory (vim's {@code 4913} write probe) never
   * make {@code state} throw. A stress test: the walk is repeated while another thread creates and
   * deletes files in the same directory.
   */
  @Test
  void filesVanishingDuringTheWalkNeverMakeStateThrow() throws Exception {
    var dir = projection();
    var stop = new java.util.concurrent.atomic.AtomicBoolean();
    var churn =
        new Thread(
            () -> {
              var i = 0;
              while (!stop.get()) {
                var file = dir.resolve(i++ % 2 == 0 ? "4913" : "churn-" + (i % 7) + ".md");
                try {
                  Files.writeString(file, "x");
                  Files.deleteIfExists(file);
                } catch (java.io.IOException ignored) {
                  // The walk may hold it; the next round tries again.
                }
              }
            });
    churn.start();
    try {
      var deadline = System.nanoTime() + java.time.Duration.ofSeconds(2).toNanos();
      while (System.nanoTime() < deadline) {
        ProjectionFiles.state(dir);
      }
    } finally {
      stop.set(true);
      churn.join();
    }
  }

  /** Review round 3: the write-back keeps a replaced file's mode. */
  @Test
  void mirrorKeepsAReplacedFilesMode() throws Exception {
    var dir = projection();
    var note = dir.resolve("a-note.md");
    var mode = java.nio.file.attribute.PosixFilePermissions.fromString("rw-------");
    Files.setPosixFilePermissions(note, mode);
    var sent = ProjectionFiles.read(dir);
    var answer = new TreeMap<String, String>();
    answer.put("index.md", "index");
    answer.put("a-note.md", "server render\n");

    ProjectionFiles.mirror(dir, answer, sent);

    assertThat(Files.readString(note)).isEqualTo("server render\n");
    assertThat(Files.getPosixFilePermissions(note)).isEqualTo(mode);
  }
}
