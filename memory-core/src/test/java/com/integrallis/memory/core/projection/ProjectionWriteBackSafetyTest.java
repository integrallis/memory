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
        caller,
        ProjectionWriteBack.DeletionEvidence.RENDER_STATE);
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
                  store.constructionOf(ProjectionScenario.SCOPE),
                  ProjectionPolicy.unlimited());
            },
            com.integrallis.memory.api.admission.MemoryGovernor.none());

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

    // Under the index evidence the REST route reads (#623); locally the render state guards this.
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
            change -> {
              assertThat(change.recordId()).isEqualTo("b-note");
              assertThat(change.detail()).contains("listed in index.md, file missing");
            });
  }

  // ---------------------------------------------------------------- review round 2 (#606)

  private void newNote(String name, String body) throws IOException {
    Files.writeString(dir.resolve(name + ".md"), "---\ntype: \"semantic\"\n---\n" + body + "\n");
  }

  /**
   * A planted {@code .<name>.md.tmp} link (committable, since the projection is committed) is never
   * written through: the render's temporary files are created fresh, and a leftover one that is not
   * a regular file is removed without being followed.
   */
  @Test
  void aPlantedTemporaryFileLinkIsNeverWrittenThrough() throws IOException {
    var victim = Files.writeString(root.resolve("victim.txt"), "VICTIM\n");
    Files.createSymbolicLink(dir.resolve(".log.md.tmp"), victim);
    Files.createSymbolicLink(dir.resolve(".new-note.md.tmp"), victim);
    newNote("new-note", "A brand new note.");

    apply();

    assertThat(Files.readString(victim)).isEqualTo("VICTIM\n");
    assertThat(Files.isSymbolicLink(dir.resolve("log.md"))).isFalse();
    assertThat(Files.isSymbolicLink(dir.resolve("new-note.md"))).isFalse();
    // Not a name a render writes to, and not one it owns: left alone, never followed.
    assertThat(Files.isSymbolicLink(dir.resolve(".log.md.tmp"))).isTrue();
  }

  /** A FIFO at a temporary file's name neither hangs the render nor survives it. */
  @Test
  void aFifoAtATemporaryFilesNameDoesNotHangTheRender() throws Exception {
    var fifo = dir.resolve(".log.md.tmp");
    var made = new ProcessBuilder("mkfifo", fifo.toString()).start();
    org.junit.jupiter.api.Assumptions.assumeTrue(made.waitFor() == 0, "mkfifo is available");
    newNote("new-note", "A brand new note.");
    var executor =
        java.util.concurrent.Executors.newSingleThreadExecutor(
            r -> {
              var t = new Thread(r);
              t.setDaemon(true);
              return t;
            });
    var run =
        executor.submit((java.util.concurrent.Callable<ProjectionWriteBack.Report>) () -> apply());
    try {
      run.get(20, java.util.concurrent.TimeUnit.SECONDS);
    } catch (java.util.concurrent.TimeoutException hung) {
      try (var in = Files.newInputStream(fifo)) {
        in.readAllBytes();
      }
      throw new AssertionError("the render hung on a FIFO at .log.md.tmp", hung);
    } finally {
      executor.shutdownNow();
    }
    assertThat(dir.resolve("new-note.md")).isRegularFile();
  }

  /**
   * Review round 3: only the render's own temporary files are cleaned up, and only once they are
   * old enough not to belong to a sync still running. A user's hidden file that merely looks like
   * one, and another sync's fresh temporary file, are left alone.
   */
  @Test
  void onlyTheRendersOwnStaleTemporaryFilesAreRemoved() throws IOException {
    var stale = dir.resolve(Projection.temporaryName("log.md", "0123456789abcdef"));
    var fresh = dir.resolve(Projection.temporaryName("index.md", "fedcba9876543210"));
    var staleInHistory =
        dir.resolve("history").resolve(Projection.temporaryName("index.md", "00112233aabbccdd"));
    var userDraft = dir.resolve(".draft.md.mine.tmp");
    var legacyLooking = dir.resolve(".log.md.tmp");
    for (var file : List.of(stale, fresh, staleInHistory, userDraft, legacyLooking)) {
      Files.writeString(file, "x");
    }
    var old = java.nio.file.attribute.FileTime.from(NOW.minusSeconds(3600));
    Files.setLastModifiedTime(stale, old);
    Files.setLastModifiedTime(staleInHistory, old);
    Files.setLastModifiedTime(userDraft, old);
    Files.setLastModifiedTime(legacyLooking, old);

    apply();

    assertThat(stale).doesNotExist();
    assertThat(staleInHistory).doesNotExist();
    assertThat(fresh).exists();
    assertThat(userDraft).exists();
    assertThat(legacyLooking).exists();
  }

  /**
   * Review round 3: replacing a file keeps the mode its owner gave it, and a new file takes the
   * mode the process's umask gives any new file, as {@code Files.createFile} would.
   */
  @Test
  void aReplacedFileKeepsItsModeAndANewFileFollowsTheUmask() throws IOException {
    org.junit.jupiter.api.Assumptions.assumeTrue(
        dir.getFileSystem().supportedFileAttributeViews().contains("posix"));
    var index = dir.resolve("index.md");
    var owner = java.nio.file.attribute.PosixFilePermissions.fromString("rw-------");
    Files.setPosixFilePermissions(index, owner);
    var reference = Files.createFile(root.resolve("umask-reference"));
    newNote("new-note", "A brand new note.");
    edit("a-note.md", "on Tuesdays", "on Fridays");

    var report = apply();

    assertThat(report.render().written()).contains("index.md");
    assertThat(Files.getPosixFilePermissions(index)).isEqualTo(owner);
    var created = report.of(Kind.SUPERSEDED).getFirst().detail() + ".md";
    assertThat(Files.getPosixFilePermissions(dir.resolve(created)))
        .isEqualTo(Files.getPosixFilePermissions(reference));
  }

  /**
   * Review round 3: a FIFO swapped in between the type check and the open never hangs the read; the
   * file reads as changed.
   */
  @Test
  void aFifoSwappedInAfterTheTypeCheckDoesNotHangTheRead() throws Exception {
    var file = dir.resolve("a-note.md");
    var abandonedBefore = Projection.abandonedOpens();
    var read =
        java.util.concurrent.CompletableFuture.supplyAsync(
            () -> {
              try {
                return Projection.readRegular(
                    file,
                    () -> {
                      try {
                        Files.delete(file);
                        var made = new ProcessBuilder("mkfifo", file.toString()).start().waitFor();
                        org.junit.jupiter.api.Assumptions.assumeTrue(made == 0, "mkfifo");
                      } catch (IOException | InterruptedException e) {
                        throw new IllegalStateException(e);
                      }
                    });
              } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
              }
            });

    assertThat(read.get(30, java.util.concurrent.TimeUnit.SECONDS)).isNull();
    // Released, not abandoned: the blocked open paired with the release and was closed.
    assertThat(Projection.abandonedOpens()).isEqualTo(abandonedBefore);
  }

  /**
   * Issue #624, probe P13: a FIFO swapped in after the type check, then replaced during the wait by
   * a second FIFO that no process reads. Releasing the blocked open must not block the caller on
   * the second FIFO, nor leave a release thread blocked on it; the read answers null within its
   * bound.
   */
  @Test
  @org.junit.jupiter.api.condition.DisabledOnOs(org.junit.jupiter.api.condition.OS.WINDOWS)
  void aSecondFifoSwappedInDuringTheWaitDoesNotHangTheCaller() throws Exception {
    assumeMkfifo();
    var file = Files.writeString(dir.resolve("swap-twice.md"), "x");
    var abandonedBefore = Projection.abandonedOpens();
    var read =
        java.util.concurrent.CompletableFuture.supplyAsync(
            () -> {
              try {
                return Projection.readRegular(
                    file,
                    () -> {
                      swapForFifo(file);
                      daemon(
                          () -> {
                            pause(700);
                            swapForFifo(file);
                          });
                    });
              } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
              }
            },
            command -> daemon(command));
    try {
      assertThat(read.get(15, java.util.concurrent.TimeUnit.SECONDS)).isNull();
    } catch (java.util.concurrent.TimeoutException hung) {
      // Free the caller blocked opening the second FIFO for writing, then fail.
      daemon(
          () -> {
            try (var in = Files.newInputStream(file)) {
              in.readAllBytes();
            } catch (IOException ignored) {
              // Only freeing the hung thread.
            }
          });
      throw new AssertionError(
          "readRegular hung on a second FIFO swapped in during its wait", hung);
    }
    // Only the read-open of the unlinked first FIFO is abandoned: the release opened the second
    // FIFO without waiting for a reader, so no release thread is left blocked on it.
    assertThat(Projection.abandonedOpens()).isEqualTo(abandonedBefore + 1);
  }

  /**
   * Issue #624, probe P14: a FIFO swapped in after the type check, then unlinked during the wait.
   * Nothing can pair with the blocked open any more, so it is abandoned (and counted); the caller
   * gets null within the bound instead of after a further ten-second wait.
   */
  @Test
  @org.junit.jupiter.api.condition.DisabledOnOs(org.junit.jupiter.api.condition.OS.WINDOWS)
  void aFifoUnlinkedDuringTheWaitIsAbandonedAndTheCallerReturnsPromptly() throws Exception {
    assumeMkfifo();
    var file = Files.writeString(dir.resolve("swap-unlink.md"), "x");
    var abandonedBefore = Projection.abandonedOpens();
    var started = System.nanoTime();

    var text =
        Projection.readRegular(
            file,
            () -> {
              swapForFifo(file);
              daemon(
                  () -> {
                    pause(700);
                    try {
                      Files.delete(file);
                    } catch (IOException e) {
                      throw new java.io.UncheckedIOException(e);
                    }
                  });
            });

    var elapsed = java.time.Duration.ofNanos(System.nanoTime() - started);
    assertThat(text).isNull();
    assertThat(elapsed).isLessThan(java.time.Duration.ofSeconds(8));
    assertThat(Projection.abandonedOpens()).isEqualTo(abandonedBefore + 1);
  }

  private static void assumeMkfifo() throws Exception {
    var probe = Files.createTempDirectory("mkfifo-probe");
    try {
      var made = new ProcessBuilder("mkfifo", probe.resolve("p").toString()).start().waitFor() == 0;
      org.junit.jupiter.api.Assumptions.assumeTrue(made, "mkfifo is available");
    } catch (IOException noMkfifo) {
      org.junit.jupiter.api.Assumptions.abort("mkfifo is not available: " + noMkfifo);
    } finally {
      Files.deleteIfExists(probe.resolve("p"));
      Files.delete(probe);
    }
  }

  /** Replaces whatever is at {@code file} with a new FIFO. */
  private static void swapForFifo(Path file) {
    try {
      Files.deleteIfExists(file);
      var made = new ProcessBuilder("mkfifo", file.toString()).start().waitFor();
      if (made != 0) {
        throw new IllegalStateException("mkfifo " + file + " exited " + made);
      }
    } catch (IOException e) {
      throw new java.io.UncheckedIOException(e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }

  private static void pause(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }

  /** Runs {@code task} on a daemon thread, so a hang cannot keep the test JVM alive. */
  private static void daemon(Runnable task) {
    var thread = new Thread(task);
    thread.setDaemon(true);
    thread.start();
  }

  /**
   * A file swapped for a link after the directory was read is never read through: what is admitted
   * is what the sync read, and the re-render leaves the link alone instead of failing.
   */
  @Test
  void aLinkSwappedInAfterTheReadIsNeverReadThrough() throws IOException {
    var secret = Files.writeString(root.resolve("credentials"), "aws_secret_access_key = abc123\n");
    newNote("aaa", "First new note.");
    newNote("zzz", "Second new note.");
    var caller =
        new ProjectionWriteBack.Caller(
            record -> {
              if (record.id().equals("aaa")) {
                try {
                  Files.delete(dir.resolve("zzz.md"));
                  Files.createSymbolicLink(dir.resolve("zzz.md"), secret);
                } catch (IOException e) {
                  throw new java.io.UncheckedIOException(e);
                }
              }
              return record;
            },
            record -> {},
            MemoryStore.CandidateAccess.system("test: a link swapped in mid-sync"),
            () ->
                new ProjectionWriteBack.Snapshot(
                    store.records(ProjectionScenario.SCOPE),
                    store.journalEntries(ProjectionScenario.SCOPE),
                    store.constructionOf(ProjectionScenario.SCOPE),
                    ProjectionPolicy.unlimited()),
            com.integrallis.memory.api.admission.MemoryGovernor.none());

    apply(caller);

    assertThat(store.get(ProjectionScenario.SCOPE, "zzz").map(MemoryRecord::content).orElse(""))
        .doesNotContain("aws_secret");
    assertThat(Files.readString(secret)).isEqualTo("aws_secret_access_key = abc123\n");
    assertThat(Files.isSymbolicLink(dir.resolve("zzz.md"))).isTrue();
  }

  /** A hard link shares its contents with a file outside the projection: refused, never read. */
  @Test
  void aHardLinkedFileIsARefusedChangeAndIsNeverRead() throws IOException {
    var secret = Files.writeString(root.resolve("secrets.txt"), "db_password = hunter2\n");
    try {
      Files.createLink(dir.resolve("creds.md"), secret);
    } catch (UnsupportedOperationException noHardLinks) {
      org.junit.jupiter.api.Assumptions.assumeTrue(false, "hard links are not supported here");
    }

    var report = apply();

    assertThat(report.of(Kind.REFUSED))
        .singleElement()
        .satisfies(
            change -> {
              assertThat(change.path()).isEqualTo("creds.md");
              assertThat(change.detail()).contains("hard link");
            });
    assertThat(store.get(ProjectionScenario.SCOPE, "creds")).isEmpty();
    assertThat(Files.readString(secret)).isEqualTo("db_password = hunter2\n");
  }
}
