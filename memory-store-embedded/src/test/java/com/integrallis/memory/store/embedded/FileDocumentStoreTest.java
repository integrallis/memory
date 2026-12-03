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
package com.integrallis.memory.store.embedded;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * What durability has to mean here: the store survives a restart, a torn final record costs only
 * that record, and no value — however adversarial — can forge a record boundary.
 */
class FileDocumentStoreTest {

  @TempDir Path directory;

  private Path log() {
    return directory.resolve("documents.log");
  }

  @Test
  void whatWasWrittenSurvivesAReopen() {
    try (var store = new FileDocumentStore(log())) {
      store.put("memory:acme:jordan:m1", "first");
      store.put("memory:acme:jordan:m2", "second");
      store.put("memory:acme:jordan:m1", "first, revised");
      store.delete("memory:acme:jordan:m2");
    }

    try (var reopened = new FileDocumentStore(log())) {
      assertThat(reopened.get("memory:acme:jordan:m1")).contains("first, revised");
      assertThat(reopened.get("memory:acme:jordan:m2")).isEmpty();
      assertThat(reopened.size()).isEqualTo(1);
      assertThat(reopened.keysWithPrefix("memory:acme:jordan:"))
          .containsExactly("memory:acme:jordan:m1");
    }
  }

  @Test
  void valuesThatMimicTheLogFormatCannotForgeARecord() {
    // Newlines, colons, digits and a fake record header — the length prefix makes all of it data.
    var adversarial = "3:x 9:not-a-key\n1:P 5:hello\nstill the same value";
    try (var store = new FileDocumentStore(log())) {
      store.put("k", adversarial);
      store.put("other", "untouched");
    }

    try (var reopened = new FileDocumentStore(log())) {
      assertThat(reopened.get("k")).contains(adversarial);
      assertThat(reopened.get("other")).contains("untouched");
      assertThat(reopened.size()).isEqualTo(2);
    }
  }

  @Test
  void aTornFinalRecordCostsOnlyThatRecord() throws Exception {
    try (var store = new FileDocumentStore(log())) {
      store.put("k1", "one");
      store.put("k2", "two");
    }
    // Simulate a crash mid-append: a truncated record with no terminating newline.
    Files.writeString(
        log(), "1:P 2:k3 0: 99:trunc", StandardCharsets.UTF_8, StandardOpenOption.APPEND);

    try (var reopened = new FileDocumentStore(log())) {
      assertThat(reopened.get("k1")).contains("one");
      assertThat(reopened.get("k2")).contains("two");
      assertThat(reopened.get("k3")).isEmpty();
      // And the store keeps working afterwards.
      reopened.put("k4", "four");
      assertThat(reopened.get("k4")).contains("four");
    }
  }

  @Test
  void writesAfterATornTailSurviveTheNextReopen() throws Exception {
    try (var store = new FileDocumentStore(log())) {
      store.put("k1", "one");
      store.put("k2", "two");
    }
    Files.writeString(
        log(), "1:P 2:k3 0: 99:trunc", StandardCharsets.UTF_8, StandardOpenOption.APPEND);

    try (var reopened = new FileDocumentStore(log())) {
      reopened.put("k4", "four");
      reopened.put("k5", "five");
    }

    try (var again = new FileDocumentStore(log())) {
      assertThat(again.tornBytesDropped()).isZero();
      assertThat(again.get("k1")).contains("one");
      assertThat(again.get("k2")).contains("two");
      assertThat(again.get("k3")).isEmpty();
      assertThat(again.get("k4")).contains("four");
      assertThat(again.get("k5")).contains("five");
    }
  }

  /**
   * A crash can stop an append at any byte, including inside a multi-byte character and just before
   * the terminating newline. Whatever the offset, the records before the tear survive, the torn one
   * does not, and records written after the reopen survive the next reopen.
   */
  @Test
  void aLogCutAtEveryByteOfItsLastRecordKeepsLaterWrites() throws Exception {
    try (var store = new FileDocumentStore(log())) {
      store.put("k1", "one");
      store.put("k2", "two");
    }
    var intact = Files.readAllBytes(log());
    try (var store = new FileDocumentStore(log())) {
      store.put("k3", "caf\u00e9 \u2014 line\nbreak \ud83d\ude00");
    }
    var full = Files.readAllBytes(log());
    for (var cut = intact.length; cut < full.length; cut++) {
      Files.write(log(), java.util.Arrays.copyOf(full, cut));
      try (var reopened = new FileDocumentStore(log())) {
        assertThat(reopened.get("k3")).as("cut at %d", cut).isEmpty();
        // The tear is reported, byte for byte; opening cuts nothing (#317), the first write does.
        assertThat(reopened.tornBytesDropped()).as("cut at %d", cut).isEqualTo(cut - intact.length);
        assertThat(Files.size(log())).as("cut at %d", cut).isEqualTo(cut);
        reopened.put("k4", "four");
        assertThat(Files.size(log())).as("cut at %d", cut).isGreaterThan(intact.length);
        reopened.put("k5", "five");
      }
      try (var again = new FileDocumentStore(log())) {
        assertThat(again.get("k1")).as("cut at %d", cut).contains("one");
        assertThat(again.get("k2")).as("cut at %d", cut).contains("two");
        assertThat(again.get("k3")).as("cut at %d", cut).isEmpty();
        assertThat(again.get("k4")).as("cut at %d", cut).contains("four");
        assertThat(again.get("k5")).as("cut at %d", cut).contains("five");
        assertThat(again.tornBytesDropped()).as("cut at %d", cut).isZero();
      }
    }
  }

  @Test
  void expiryIsRememberedAcrossAReopen() {
    var clock = new AtomicReference<>(Instant.parse("2026-03-01T00:00:00Z"));
    try (var store = new FileDocumentStore(log(), clock::get)) {
      store.put("session:s1", "working memory", Duration.ofHours(1));
      store.put("memory:m1", "long term");
    }

    clock.set(Instant.parse("2026-03-01T02:00:00Z"));
    try (var reopened = new FileDocumentStore(log(), clock::get)) {
      assertThat(reopened.get("session:s1")).isEmpty(); // expired while the process was down
      assertThat(reopened.get("memory:m1")).contains("long term");
    }
  }

  @Test
  void compactionDropsHistoryAndKeepsBeliefs() throws Exception {
    try (var store = new FileDocumentStore(log())) {
      for (var i = 0; i < 50; i++) {
        store.put("k", "value " + i); // 50 overwrites, one surviving belief
      }
      store.put("gone", "temporary");
      store.delete("gone");
      var beforeSize = Files.size(log());

      store.compact();

      assertThat(Files.size(log())).isLessThan(beforeSize);
      assertThat(store.get("k")).contains("value 49");
      assertThat(store.get("gone")).isEmpty();
    }

    try (var reopened = new FileDocumentStore(log())) {
      assertThat(reopened.get("k")).contains("value 49");
      assertThat(reopened.size()).isEqualTo(1);
    }
  }

  /** #317: a deleted value's bytes stay in the log until a compaction, and none remain after it. */
  @Test
  void aDeletedValueLeavesTheFileOnlyWhenCompactedAndWritesContinueAfterward() throws Exception {
    try (var store = new FileDocumentStore(log())) {
      store.put("erased", "Quillfeather7Z9");
      store.put("kept", "Brightwater22");
      store.delete("erased");
      assertThat(Files.readString(log())).contains("Quillfeather7Z9");

      store.compact();

      assertThat(Files.readString(log()))
          .doesNotContain("Quillfeather7Z9")
          .contains("Brightwater22");
      assertThat(Files.exists(directory.resolve("documents.log.compact"))).isFalse();
      store.put("after", "written after the compaction");
    }
    try (var reopened = new FileDocumentStore(log())) {
      assertThat(reopened.get("kept")).contains("Brightwater22");
      assertThat(reopened.get("after")).contains("written after the compaction");
      assertThat(reopened.get("erased")).isEmpty();
    }
  }

  /**
   * #317: compaction is copy-on-write. Writes made between its snapshot and its swap neither wait
   * for the rewrite nor get lost: they are carried into the new log, and replay reads the same
   * state as the live index. A value erased before the compaction is gone from the file.
   */
  @Test
  void writesDuringACompactionAreKeptAndDoNotWaitForTheRewrite() throws Exception {
    try (var store = new FileDocumentStore(log())) {
      store.put("erased", "Quillfeather7Z9");
      store.put("kept", "Brightwater22");
      store.put("overwritten", "old value");
      store.put("deleted-mid-pass", "Copperfield55");
      store.delete("erased");
      var writer = Executors.newSingleThreadExecutor();
      try {
        store.compactionHooks(
            () -> {
              // On another thread, while the compaction holds no lock: these must complete now.
              var done =
                  writer.submit(
                      () -> {
                        store.put("mid-pass", "written during the rewrite");
                        store.put("overwritten", "new value");
                        store.delete("deleted-mid-pass");
                      });
              try {
                done.get(5, TimeUnit.SECONDS);
              } catch (Exception e) {
                throw new AssertionError("a write waited for the compaction", e);
              }
            },
            () -> {});

        store.compact();
      } finally {
        writer.shutdownNow();
      }

      assertThat(Files.readString(log())).doesNotContain("Quillfeather7Z9");
      assertThat(store.get("mid-pass")).contains("written during the rewrite");
      assertThat(store.get("overwritten")).contains("new value");
      assertThat(store.get("deleted-mid-pass")).isEmpty();
      store.put("after", "written after the compaction");
    }
    try (var reopened = new FileDocumentStore(log())) {
      assertThat(reopened.get("kept")).contains("Brightwater22");
      assertThat(reopened.get("mid-pass")).contains("written during the rewrite");
      assertThat(reopened.get("overwritten")).contains("new value");
      assertThat(reopened.get("deleted-mid-pass")).isEmpty();
      assertThat(reopened.get("after")).contains("written after the compaction");
      assertThat(reopened.get("erased")).isEmpty();
    }
  }

  /**
   * #317: a compaction that fails before its rename, the way a crash mid-rewrite would stop it,
   * leaves the previous log byte for byte, and the store keeps writing to it.
   */
  @Test
  void aCompactionThatFailsBeforeItsRenameLeavesThePreviousLogWhole() throws Exception {
    var blocker = directory.resolve("documents.log.compact");
    try (var store = new FileDocumentStore(log())) {
      store.put("k", "v1");
      store.put("k", "v2");
      var before = Files.readAllBytes(log());
      // The temporary file cannot be created: a non-empty directory stands where it would go.
      Files.createDirectories(blocker);
      Files.writeString(blocker.resolve("occupied"), "x");

      org.assertj.core.api.Assertions.assertThatThrownBy(store::compact)
          .isInstanceOf(java.io.UncheckedIOException.class);

      assertThat(Files.readAllBytes(log())).isEqualTo(before);
      store.put("k", "v3");
      assertThat(store.get("k")).contains("v3");
    }
    Files.delete(blocker.resolve("occupied"));
    Files.delete(blocker);
    try (var reopened = new FileDocumentStore(log())) {
      assertThat(reopened.get("k")).contains("v3");
    }
  }

  /**
   * #317: a crash after the temporary file was written and before the rename leaves the previous
   * log in place and the temporary copy beside it. Opening ignores the copy and deletes nothing (a
   * reader may be opening during a writer's compaction); the writer deletes the copy, since it
   * holds entries a later erasure's compaction would never reach.
   */
  @Test
  void aCrashBeforeTheRenameLeavesThePreviousLogAndTheWriterDeletesTheStaleCopy() throws Exception {
    try (var store = new FileDocumentStore(log())) {
      store.put("k", "from the log");
    }
    var stale = directory.resolve("documents.log.compact");
    Files.writeString(stale, "1:P 1:k 0: 14:from the copy\n");

    try (var reopened = new FileDocumentStore(log())) {
      assertThat(reopened.get("k")).contains("from the log");
      assertThat(Files.exists(stale)).as("opening deletes nothing").isTrue();
      reopened.deleteStaleTemporaryFile();
      assertThat(Files.exists(stale)).isFalse();
    }
  }

  /**
   * #317: a reader opening the log while a writer is mid-record treats the unfinished record as not
   * yet written. It skips it in memory and never modifies the file, and the writer's record then
   * completes intact. Before, opening cut the "torn" tail, which was the writer's line.
   */
  @Test
  void aReaderOpeningMidRecordNeitherCutsTheFileNorSeesTheRecord() throws Exception {
    try (var writer = new FileDocumentStore(log())) {
      writer.put("a", "one");
      var readerSawB = new java.util.concurrent.atomic.AtomicBoolean(true);
      var unchanged = new java.util.concurrent.atomic.AtomicBoolean();
      writer.midRecordHook(
          () -> {
            try {
              var before = Files.readAllBytes(log());
              try (var reader = new FileDocumentStore(log())) {
                readerSawB.set(reader.get("b").isPresent());
                assertThat(reader.get("a")).contains("one");
                assertThat(reader.tornBytesDropped()).as("skipped, in memory").isPositive();
              }
              unchanged.set(java.util.Arrays.equals(before, Files.readAllBytes(log())));
            } catch (java.io.IOException e) {
              throw new java.io.UncheckedIOException(e);
            }
          });

      writer.put("b", "two");

      assertThat(readerSawB).as("the unfinished record is not yet written").isFalse();
      assertThat(unchanged).as("the reader left the file byte for byte").isTrue();
    }
    try (var reopened = new FileDocumentStore(log())) {
      assertThat(reopened.get("b")).contains("two");
      assertThat(reopened.tornBytesDropped()).isZero();
    }
  }

  /**
   * A torn tail a crash left is cut by the store's first write, not by opening: a store opened only
   * to read leaves it, and the first record written after it starts on a line of its own.
   */
  @Test
  void aCrashTornTailIsCutByTheFirstWriteNotByOpening() throws Exception {
    try (var store = new FileDocumentStore(log())) {
      store.put("k", "v");
    }
    Files.writeString(log(), "1:P 1:x 0: 5:torn", java.nio.file.StandardOpenOption.APPEND);
    var torn = Files.readAllBytes(log());
    try (var reader = new FileDocumentStore(log())) {
      assertThat(reader.get("k")).contains("v");
    }
    assertThat(Files.readAllBytes(log())).as("opening cut nothing").isEqualTo(torn);
    try (var writer = new FileDocumentStore(log())) {
      writer.put("after", "w");
    }
    try (var reopened = new FileDocumentStore(log())) {
      assertThat(reopened.get("after")).contains("w");
      assertThat(reopened.get("x")).isEmpty();
      assertThat(reopened.tornBytesDropped()).isZero();
    }
  }

  /**
   * #317 (ReaderTempDelete): a reader opening the log while a writer compacts it, between the
   * temporary file's completion and its rename, neither deletes the file nor fails the compaction,
   * and every entry, the ones written during the compaction included, is there afterwards.
   */
  @Test
  void aReaderOpeningDuringACompactionDoesNotFailIt() throws Exception {
    try (var writer = new FileDocumentStore(log())) {
      for (var i = 0; i < 1000; i++) {
        writer.put("k" + i, "v" + i);
      }
      for (var i = 0; i < 500; i++) {
        writer.delete("k" + i);
      }
      var readerSaw = new java.util.concurrent.atomic.AtomicBoolean();
      writer.compactionHooks(
          () -> writer.put("during", "x"),
          () -> {
            try (var reader = new FileDocumentStore(log())) {
              readerSaw.set(reader.get("k999").isPresent());
            }
          });

      writer.compact();

      assertThat(readerSaw).isTrue();
      writer.put("after", "y");
    }
    try (var reopened = new FileDocumentStore(log())) {
      assertThat(reopened.get("k1")).isEmpty();
      assertThat(reopened.get("k700")).contains("v700");
      assertThat(reopened.get("during")).contains("x");
      assertThat(reopened.get("after")).contains("y");
      assertThat(reopened.tornBytesDropped()).isZero();
    }
  }

  @Test
  void putIfAbsentHoldsAcrossRestarts() {
    try (var store = new FileDocumentStore(log())) {
      assertThat(store.putIfAbsent("k", "first")).isTrue();
      assertThat(store.putIfAbsent("k", "second")).isFalse();
    }
    try (var reopened = new FileDocumentStore(log())) {
      assertThat(reopened.putIfAbsent("k", "third")).isFalse();
      assertThat(reopened.get("k")).contains("first");
    }
  }

  /**
   * The read an object-store floor ships the log by (#61): consecutive reads concatenate to the log
   * byte for byte, a compaction restarts the read at 0, and a torn tail is never included.
   */
  @Test
  void committedReadsConcatenateToTheLogAndRestartAfterACompaction() throws Exception {
    try (var store = new FileDocumentStore(log())) {
      store.put("a", "one\nwith a newline");
      var first = store.readCommitted(0, 0, Integer.MAX_VALUE);
      assertThat(first.offset()).isZero();
      store.put("b", "two");
      store.delete("a");
      var second =
          store.readCommitted(first.offset() + first.bytes().length, first.compactions(), 1 << 20);
      assertThat(second.offset()).isEqualTo(first.bytes().length);
      var shipped = new java.io.ByteArrayOutputStream();
      shipped.write(first.bytes());
      shipped.write(second.bytes());
      assertThat(shipped.toByteArray()).isEqualTo(Files.readAllBytes(log()));
      assertThat(second.truncated()).isFalse();

      store.compact();
      var afterCompaction =
          store.readCommitted(
              second.offset() + second.bytes().length, second.compactions(), Integer.MAX_VALUE);
      assertThat(afterCompaction.offset()).as("a rewritten log is read again from 0").isZero();
      assertThat(afterCompaction.compactions()).isEqualTo(second.compactions() + 1);
      assertThat(afterCompaction.bytes()).isEqualTo(Files.readAllBytes(log()));

      var cut = store.readCommitted(0, afterCompaction.compactions(), 3);
      assertThat(cut.bytes()).hasSize(3);
      assertThat(cut.truncated()).isTrue();
    }
  }

  @Test
  void aCommittedReadNeverIncludesATornTail() throws Exception {
    try (var store = new FileDocumentStore(log())) {
      store.put("a", "one");
    }
    var whole = Files.readAllBytes(log());
    Files.write(
        log(), "1:P 1:b 0: 9:unfinis".getBytes(StandardCharsets.UTF_8), StandardOpenOption.APPEND);
    try (var reopened = new FileDocumentStore(log())) {
      var read = reopened.readCommitted(0, 0, Integer.MAX_VALUE);
      assertThat(read.bytes()).isEqualTo(whole);
      assertThat(read.end()).isEqualTo(whole.length);
    }
  }

  /**
   * #61: a compaction writes the next incarnation as the log's first record, so a compacted log is
   * never a byte prefix of the log it replaced, even when it only dropped the tail; replay skips
   * the record, and the incarnation can be read without opening the store.
   */
  @Test
  void aCompactedLogIsANewIncarnationAndNeverAPrefixOfTheOldOne() throws Exception {
    try (var store = new FileDocumentStore(log())) {
      store.put("a", "kept");
      store.put("z", "dropped by the compaction");
      assertThat(store.incarnation()).isZero();
      var before = Files.readAllBytes(log());
      store.delete("z");
      store.compact();
      var after = Files.readAllBytes(log());
      assertThat(store.incarnation()).isEqualTo(1);
      assertThat(FileDocumentStore.incarnationOf(log())).isEqualTo(1);
      var common = Math.min(after.length, before.length);
      assertThat(java.util.Arrays.equals(after, 0, common, before, 0, common))
          .as("the compacted log is not a prefix of the old one")
          .isFalse();
      store.compact();
      assertThat(store.incarnation()).isEqualTo(2);
    }
    try (var reopened = new FileDocumentStore(log())) {
      assertThat(reopened.incarnation()).isEqualTo(2);
      assertThat(reopened.get("a")).contains("kept");
      assertThat(reopened.get("z")).isEmpty();
      assertThat(reopened.size()).isEqualTo(1);
    }
    assertThat(FileDocumentStore.incarnationOf(directory.resolve("missing.log"))).isZero();
  }
}
