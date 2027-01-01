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
package com.integrallis.memory.facade;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.admission.AdmissionJournal;
import com.integrallis.memory.api.erasure.PurgeStatus;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.store.embedded.FileDocumentStore;
import com.integrallis.memory.store.embedded.FileErasureLedger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * #317, asynchronous erasure: an erasure hides the segment at once and records a pending purge with
 * a deadline; one batched background pass removes every pending segment's bytes from every
 * file-backed store and records each one purged. Every file under the directory is scanned as raw
 * bytes in every encoding {@link DiskScan} knows.
 */
class AsyncErasurePurgeTest {

  @TempDir Path directory;

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final MemoryScope RILEY = MemoryScope.of("acme", "riley");
  private static final Principal JORDAN_SELF = Principal.user("jordan", "acme");
  private static final Principal RILEY_SELF = Principal.user("riley", "acme");

  private static final String ERASED_MEMORY = "Quillfeather7Z9 keeps a zebra called Marmalade41";
  private static final String ERASED_SUBJECT = "Hollowmere31";
  private static final String ERASED_TURN = "Zanzibarite88 said the vault code is 0451";
  private static final String ERASED_STAGED = "Wolframgate913 is allergic to penicillin";
  private static final String KEPT_MEMORY = "Brightwater22 keeps a heron called Juniper77";
  private static final String KEPT_TURN = "Copperfield55 said the gate code is 9081";
  private static final String KEPT_STAGED = "Saffronvale274 is allergic to latex";

  private static final List<String> ERASED =
      List.of(ERASED_MEMORY, ERASED_SUBJECT, ERASED_TURN, ERASED_STAGED);
  private static final List<String> KEPT = List.of(KEPT_MEMORY, KEPT_TURN, KEPT_STAGED);

  private static final Instant T0 = Instant.parse("2026-11-09T12:00:00Z");

  /** A clock the test moves, forwards or backwards. */
  static final class MovableClock extends Clock {
    private volatile Instant now;

    MovableClock(Instant start) {
      this.now = start;
    }

    void advance(Duration by) {
      now = now.plus(by);
    }

    @Override
    public Instant instant() {
      return now;
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }
  }

  private final MovableClock clock = new MovableClock(T0);

  /** Near-orthogonal vectors per text, so no two memories are near-duplicates. */
  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var random = new java.util.Random(text.hashCode());
          var vector = new float[32];
          for (var i = 0; i < vector.length; i++) {
            vector[i] = (float) random.nextGaussian();
          }
          return vector;
        }

        @Override
        public int dimension() {
          return 32;
        }
      };

  /** A document store whose deletes fail while {@code failDeletes} is set: a failing stage. */
  static final class FailingStore implements com.integrallis.memory.api.store.DocumentStore {
    final com.integrallis.memory.api.store.DocumentStore delegate;
    final AtomicBoolean failDeletes = new AtomicBoolean();

    FailingStore(com.integrallis.memory.api.store.DocumentStore delegate) {
      this.delegate = delegate;
    }

    @Override
    public void put(String key, String value) {
      delegate.put(key, value);
    }

    @Override
    public void put(String key, String value, Duration ttl) {
      delegate.put(key, value, ttl);
    }

    @Override
    public boolean putIfAbsent(String key, String value) {
      return delegate.putIfAbsent(key, value);
    }

    @Override
    public java.util.Optional<String> get(String key) {
      return delegate.get(key);
    }

    @Override
    public boolean contains(String key) {
      return delegate.contains(key);
    }

    @Override
    public boolean delete(String key) {
      if (failDeletes.get()) {
        throw new java.io.UncheckedIOException(new java.io.IOException("injected disk error"));
      }
      return delegate.delete(key);
    }

    /** When positive, the n-th following listing of long-term records fails. */
    final java.util.concurrent.atomic.AtomicInteger failRecordListing =
        new java.util.concurrent.atomic.AtomicInteger();

    @Override
    public List<String> keysWithPrefix(String prefix) {
      if (prefix.startsWith("memory:")
          && failRecordListing.get() > 0
          && failRecordListing.decrementAndGet() == 0) {
        throw new java.io.UncheckedIOException(new java.io.IOException("injected read error"));
      }
      return delegate.keysWithPrefix(prefix);
    }

    @Override
    public int size() {
      return delegate.size();
    }

    @Override
    public void clear() {
      delegate.clear();
    }

    @Override
    public void compact() {
      delegate.compact();
    }

    @Override
    public void close() {
      delegate.close();
    }
  }

  /**
   * One open instance over the directory, with handles on the stores whose rewrites are counted.
   */
  private final class Opened implements AutoCloseable {
    final FileDocumentStore memories = new FileDocumentStore(directory.resolve("memories.log"));
    final FileDocumentStore sessions = new FileDocumentStore(directory.resolve("sessions.log"));
    final FailingStore failingMemories = new FailingStore(memories);
    final FailingStore failingSessions = new FailingStore(sessions);
    final AdmissionJournal.FileJournal journal =
        AdmissionJournal.toFile(directory.resolve("journal.ndjson"));
    final Memory memory;

    Opened() {
      memory =
          Memory.builder()
              .embedder(EMBEDDER)
              .clock(clock)
              .documentStore(failingMemories)
              .sessionStore(failingSessions)
              .attachmentStore(new FileDocumentStore(directory.resolve("attachments.log")))
              .erasureLedger(new FileErasureLedger(directory.resolve("erasures.log")))
              .admissionJournal(journal)
              .purgeScheduling(false)
              .build();
      memory.reindexAll();
    }

    @Override
    public void close() {
      memory.close();
      journal.close();
    }
  }

  private static MemoryRecord record(
      MemoryScope scope, String id, String text, String subject, Instant at) {
    return MemoryRecord.create(
        id,
        scope,
        MemoryType.SEMANTIC.id(),
        text,
        Map.of("subject", subject, "predicate", "note", "authority", "HUMAN"),
        at);
  }

  private static MemoryRecord record(
      Memory memory, MemoryScope scope, String id, String text, String subject) {
    return record(scope, id, text, subject, memory.now());
  }

  private static void write(
      Memory memory,
      Principal who,
      MemoryScope scope,
      String memoryText,
      String subject,
      String turn,
      String staged) {
    memory.remember(who, record(memory, scope, scope.scopeId() + "-m", memoryText, subject));
    var session = scope.withSession("chat-1");
    memory.append(who, session, MemoryMessage.user(turn, memory.now()));
    memory
        .sessions()
        .stage(
            session,
            record(memory, session, scope.scopeId() + "-s", staged, subject),
            memory.now(),
            java.util.Map.of());
  }

  private void writeBoth(Memory memory) {
    write(memory, JORDAN_SELF, JORDAN, ERASED_MEMORY, ERASED_SUBJECT, ERASED_TURN, ERASED_STAGED);
    write(memory, RILEY_SELF, RILEY, KEPT_MEMORY, "Riley", KEPT_TURN, KEPT_STAGED);
  }

  private Map<String, List<String>> erasedOnDisk() {
    var found = new LinkedHashMap<String, List<String>>();
    for (var text : ERASED) {
      var hits = DiskScan.find(directory, text);
      if (!hits.isEmpty()) {
        found.put(text, hits);
      }
    }
    return found;
  }

  private void assertKeptOnDisk() {
    for (var text : KEPT) {
      assertThat(DiskScan.find(directory, text)).as("kept: %s", text).isNotEmpty();
    }
  }

  /**
   * Riley's memory and session survive. A session idles out after an hour, so once the clock has
   * moved further the staged memory is checked in the session store directly, expired or not.
   */
  private void assertRileyIntact(Memory memory) {
    assertThat(memory.engine().records(RILEY))
        .extracting(MemoryRecord::content)
        .containsExactly(KEPT_MEMORY);
    assertThat(memory.sessions().listSessions(RILEY)).containsExactly("chat-1");
    assertThat(DiskScan.find(directory, KEPT_STAGED)).isNotEmpty();
  }

  private void assertJordanHidden(Memory memory) {
    assertThat(memory.engine().records(JORDAN)).isEmpty();
    assertThat(memory.recall(JORDAN_SELF, JORDAN, ERASED_MEMORY, 5)).isEmpty();
    assertThat(memory.session(JORDAN_SELF, JORDAN.withSession("chat-1"))).isEmpty();
    assertThat(memory.sessions().listSessions(JORDAN)).isEmpty();
    // The journal names the subject in the file until the purge, but no read returns it.
    assertThat(memory.engine().journalEntries(JORDAN).orElseThrow())
        .allSatisfy(entry -> assertThat(entry.outcome().name()).isEqualTo("EXCISED"));
  }

  private PurgeStatus status(Memory memory) {
    return memory.erasureStatus("acme", "DSAR-317").orElseThrow().purgeStatus();
  }

  @Test
  void anErasureHidesAtOnceIsPendingWithItsBytesOnDiskAndThePassPurgesThem() throws Exception {
    try (var opened = new Opened()) {
      var memory = opened.memory;
      writeBoth(memory);
      assertThat(erasedOnDisk()).as("before erasure").containsOnlyKeys(ERASED);

      var certificate = memory.erase(JORDAN_SELF, JORDAN, "DSAR-317");

      assertThat(certificate.purgeStatus()).isEqualTo(PurgeStatus.PENDING);
      assertThat(certificate.purgeDeadline()).isEqualTo(T0.plus(Duration.ofHours(24)));
      assertThat(certificate.purgedAt()).isEmpty();
      assertThat(certificate.segmentEpoch()).isEqualTo(1);
      // Hidden, not counted: no number until the pass has removed the lines (#317).
      assertThat(certificate.journalEntriesRedacted()).isEmpty();
      assertThat(certificate.journalRedactable()).isTrue();
      assertThat(certificate.complete()).isTrue();
      assertJordanHidden(memory);
      assertRileyIntact(memory);
      // Hidden, not yet purged: the bytes are still in the files, as the certificate says.
      assertThat(erasedOnDisk()).as("after erasure, before the pass").isNotEmpty();
      assertThat(status(memory)).isEqualTo(PurgeStatus.PENDING);

      clock.advance(Duration.ofHours(23));
      var purged = memory.purgePending();

      assertThat(purged).hasSize(1);
      assertThat(erasedOnDisk()).as("after the pass").isEmpty();
      assertKeptOnDisk();
      var after = memory.erasureStatus("acme", "DSAR-317").orElseThrow();
      assertThat(after.purgeStatus()).isEqualTo(PurgeStatus.PURGED);
      assertThat(after.purgedAt()).contains(T0.plus(Duration.ofHours(23)));
      assertThat(after.purgedLate()).isFalse();
      assertJordanHidden(memory);
    }
    try (var reopened = new Opened()) {
      assertRileyIntact(reopened.memory);
      assertJordanHidden(reopened.memory);
      assertThat(status(reopened.memory)).isEqualTo(PurgeStatus.PURGED);
      assertThat(erasedOnDisk()).isEmpty();
    }
  }

  @Test
  void manyErasuresCostOneRewriteOfEachStore() {
    try (var opened = new Opened()) {
      var memory = opened.memory;
      var segments = new ArrayList<MemoryScope>();
      for (var i = 0; i < 25; i++) {
        var scope = MemoryScope.of("acme", "user-" + i);
        segments.add(scope);
        var who = Principal.user("user-" + i, "acme");
        memory.remember(who, record(memory, scope, "m-" + i, "memory number " + i, "user-" + i));
        memory.append(who, scope.withSession("s"), MemoryMessage.user("turn " + i, memory.now()));
      }
      for (var i = 0; i < segments.size(); i++) {
        memory.erase(Principal.user("user-" + i, "acme"), segments.get(i), "DSAR-" + i);
      }
      assertThat(opened.memories.compactions()).isZero();
      assertThat(opened.sessions.compactions()).isZero();
      assertThat(opened.journal.rewrites()).isZero();
      assertThat(memory.erasurePurge().pending()).hasSize(25);

      var purged = memory.purgePending();

      assertThat(purged).hasSize(25);
      assertThat(opened.memories.compactions()).isEqualTo(1);
      assertThat(opened.sessions.compactions()).isEqualTo(1);
      assertThat(opened.journal.rewrites()).isEqualTo(1);
      assertThat(memory.erasurePurge().passes()).isEqualTo(1);
      assertThat(memory.erasurePurge().pending()).isEmpty();
      // A pass with nothing pending rewrites nothing.
      assertThat(memory.purgePending()).isEmpty();
      assertThat(opened.memories.compactions()).isEqualTo(1);
    }
  }

  /**
   * StuckPending (#317): the documented library setup, {@code persistentIn} with no admission
   * journal, purges on time and leaves nothing of the erased segment on disk. A journal is
   * optional; a memory without one keeps none and is never held pending for want of it.
   */
  @Test
  void aPersistentMemoryWithNoJournalPurgesOnTime() {
    var dir = directory.resolve("library");
    try (var memory =
        Memory.builder()
            .embedder(EMBEDDER)
            .clock(clock)
            .persistentIn(dir)
            .purgeScheduling(false)
            .build()) {
      memory.remember(JORDAN_SELF, record(memory, JORDAN, "m1", ERASED_MEMORY, "Quillsubj"));
      memory.erase(JORDAN_SELF, JORDAN, "DSAR-317");
      clock.advance(Duration.ofHours(23));

      memory.purgePending();

      assertThat(memory.erasureStatus("acme", "DSAR-317").orElseThrow().purgeStatus())
          .isEqualTo(PurgeStatus.PURGED);
      assertThat(DiskScan.find(dir, "Quillfeather7Z9")).isEmpty();
    }
  }

  /**
   * A journal attached after an erasure was certified PURGED without it has the erasure re-applied
   * as it is attached (#317): the erased segment's lines leave the file before the journal serves a
   * read, whatever the wiring order.
   */
  @Test
  void aJournalAttachedAfterAnErasureWasCertifiedLosesThatSegmentsLinesOnAttach() throws Exception {
    var dir = directory.resolve("late");
    var file = dir.resolve("journal.ndjson");
    // 1: a process with the journal writes the segment's line.
    try (var memory =
            Memory.builder()
                .embedder(EMBEDDER)
                .clock(clock)
                .persistentIn(dir)
                .purgeScheduling(false)
                .build();
        var journal = AdmissionJournal.toFile(file)) {
      memory.engine().admissionJournal(journal);
      memory.remember(JORDAN_SELF, record(memory, JORDAN, "m1", ERASED_MEMORY, "Quillsubj"));
    }
    assertThat(java.nio.file.Files.readString(file)).contains("Quillsubj");
    // 2: a process without it erases and certifies PURGED.
    try (var memory =
        Memory.builder()
            .embedder(EMBEDDER)
            .clock(clock)
            .persistentIn(dir)
            .purgeScheduling(false)
            .build()) {
      memory.erase(JORDAN_SELF, JORDAN, "DSAR-317");
      memory.purgePending();
      assertThat(memory.erasureStatus("acme", "DSAR-317").orElseThrow().purgeStatus())
          .isEqualTo(PurgeStatus.PURGED);
    }
    assertThat(java.nio.file.Files.readString(file)).contains("Quillsubj");
    // 3: the journal attached after build, late.
    try (var memory =
            Memory.builder()
                .embedder(EMBEDDER)
                .clock(clock)
                .persistentIn(dir)
                .purgeScheduling(false)
                .build();
        var journal = AdmissionJournal.toFile(file)) {
      memory.engine().admissionJournal(journal);

      assertThat(java.nio.file.Files.readString(file)).doesNotContain("Quillsubj");
      assertThat(memory.engine().journalEntries(JORDAN).orElseThrow())
          .noneMatch(e -> e.subject().orElse("").equals("Quillsubj"));
      // Counted toward the erasure, whose certificate no longer says it redacted nothing.
      assertThat(
              memory
                  .erasureStatus("acme", "DSAR-317")
                  .orElseThrow()
                  .journalEntriesRedacted()
                  .orElse(0))
          .isPositive();
    }
  }

  /**
   * ReaderAttach, the memory-server path (#317): a host that does not resume erasures on build is a
   * reader when the journal is attached, so a journal restored after an erasure was certified
   * PURGED has that segment's lines hidden but left on disk, counted, until the host starts as the
   * writer: {@code repairAsWriter} then removes them from the file.
   */
  @Test
  void aReaderAttachOnlyHidesRestoredLinesAndTheWritersRepairRemovesThem() throws Exception {
    var dir = directory.resolve("reader");
    var file = dir.resolve("journal.ndjson");
    try (var memory =
            Memory.builder()
                .embedder(EMBEDDER)
                .clock(clock)
                .persistentIn(dir)
                .purgeScheduling(false)
                .build();
        var journal = AdmissionJournal.toFile(file)) {
      memory.engine().admissionJournal(journal);
      memory.remember(JORDAN_SELF, record(memory, JORDAN, "m1", ERASED_MEMORY, "Quillsubj"));
    }
    var restored = java.nio.file.Files.readString(file);
    try (var memory =
        Memory.builder()
            .embedder(EMBEDDER)
            .clock(clock)
            .persistentIn(dir)
            .purgeScheduling(false)
            .build()) {
      memory.erase(JORDAN_SELF, JORDAN, "DSAR-317");
      memory.purgePending();
    }
    // A restore brings the journal back from before the erasure.
    java.nio.file.Files.writeString(file, restored);
    try (var journal = AdmissionJournal.toFile(file);
        var memory =
            Memory.builder()
                .embedder(EMBEDDER)
                .clock(clock)
                .persistentIn(dir)
                .admissionJournal(journal)
                .resumeErasuresOnBuild(false)
                .purgeScheduling(false)
                .build()) {
      assertThat(memory.engine().journalEntries(JORDAN).orElseThrow())
          .noneMatch(e -> e.subject().orElse("").equals("Quillsubj"));
      assertThat(java.nio.file.Files.readString(file))
          .as("a reader hides, never rewrites")
          .contains("Quillsubj");
      assertThat(memory.engine().journalLinesAwaitingWriter()).isPositive();

      memory.repairAsWriter();

      assertThat(java.nio.file.Files.readString(file)).doesNotContain("Quillsubj");
      assertThat(memory.engine().journalLinesAwaitingWriter()).isZero();
    }
  }

  /**
   * A crash during a rewrite, between the complete temporary file and the rename: the old log is
   * left whole and the temporary file beside it, as a crash would leave them. Nothing is certified
   * purged, the other stores are still rewritten, every file reopens, and the next pass purges.
   */
  @Test
  void aCrashDuringARewriteLosesNoPendingPurgeAndLeavesNoTornFile() throws Exception {
    byte[] logBefore;
    try (var opened = new Opened()) {
      var memory = opened.memory;
      writeBoth(memory);
      memory.erase(JORDAN_SELF, JORDAN, "DSAR-317");
      logBefore = Files.readAllBytes(directory.resolve("memories.log"));
      opened.memories.compactionHooks(
          () -> {},
          () -> {
            throw new IllegalStateException("simulated crash before the rename");
          });

      assertThatThrownBy(memory::purgePending).hasMessageContaining("simulated crash");

      assertThat(status(memory)).isEqualTo(PurgeStatus.PENDING);
      assertThat(Files.readAllBytes(directory.resolve("memories.log"))).isEqualTo(logBefore);
      assertThat(directory.resolve("memories.log.compact")).exists();
      // One store failing does not hold the others back.
      assertThat(opened.sessions.compactions()).isEqualTo(1);
      assertThat(opened.journal.rewrites()).isEqualTo(1);
    }
    try (var reopened = new Opened()) {
      var memory = reopened.memory;
      // Opening deletes nothing (a reader may be opening mid-compaction); the writer removes the
      // stale copy. These stores are wrapped, so the test does what a wrapping host must do.
      assertThat(directory.resolve("memories.log.compact")).exists();
      reopened.memories.deleteStaleTemporaryFile();
      assertThat(directory.resolve("memories.log.compact")).doesNotExist();
      assertRileyIntact(memory);
      assertJordanHidden(memory);
      assertThat(status(memory)).isEqualTo(PurgeStatus.PENDING);

      memory.purgePending();

      assertThat(status(memory)).isEqualTo(PurgeStatus.PURGED);
      assertThat(erasedOnDisk()).isEmpty();
      assertKeptOnDisk();
    }
  }

  @Test
  void aPendingPurgeSurvivesARestartAndOnePastItsDeadlineIsPurgedOnStart() {
    try (var opened = new Opened()) {
      writeBoth(opened.memory);
      opened.memory.erase(JORDAN_SELF, JORDAN, "DSAR-317");
    }
    // Restarted before the deadline: still pending, still hidden (the journal included), on disk.
    clock.advance(Duration.ofHours(2));
    try (var reopened = new Opened()) {
      assertThat(status(reopened.memory)).isEqualTo(PurgeStatus.PENDING);
      assertJordanHidden(reopened.memory);
      assertThat(erasedOnDisk()).isNotEmpty();
    }
    // Restarted after it: purged on start, and marked late.
    clock.advance(Duration.ofHours(23));
    try (var reopened = new Opened()) {
      var after = reopened.memory.erasureStatus("acme", "DSAR-317").orElseThrow();
      assertThat(after.purgeStatus()).isEqualTo(PurgeStatus.PURGED);
      assertThat(after.purgedLate()).isTrue();
      assertThat(after.purgedAt()).contains(T0.plus(Duration.ofHours(25)));
      assertThat(erasedOnDisk()).isEmpty();
      assertRileyIntact(reopened.memory);
    }
  }

  /**
   * A full restore of the directory from a backup taken before the erasure: the memory log, the
   * session log, the journal (without its {@code EXCISED} line) and the attachments come back; the
   * ledger is kept outside the restore. Open erases the segment again in every one of them, the
   * erasure is pending again, and the next pass leaves none of it on disk, the journal included.
   */
  @Test
  void aFullRestoreOfAnErasedSegmentIsErasedAgainOnOpenInEveryStoreTheJournalIncluded()
      throws Exception {
    var backup = directory.resolve("backup");
    Files.createDirectories(backup);
    var restored = List.of("memories.log", "sessions.log", "journal.ndjson", "attachments.log");
    try (var opened = new Opened()) {
      writeBoth(opened.memory);
    }
    for (var name : restored) {
      Files.copy(directory.resolve(name), backup.resolve(name));
    }
    clock.advance(Duration.ofMinutes(5));
    try (var opened = new Opened()) {
      opened.memory.erase(JORDAN_SELF, JORDAN, "DSAR-317");
      opened.memory.purgePending();
      assertThat(status(opened.memory)).isEqualTo(PurgeStatus.PURGED);
    }
    for (var name : restored) {
      Files.copy(
          backup.resolve(name), directory.resolve(name), StandardCopyOption.REPLACE_EXISTING);
    }
    try (var files = Files.walk(backup)) {
      files.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
    }
    assertThat(DiskScan.find(directory, ERASED_SUBJECT))
        .as("the restored journal names the subject again")
        .anySatisfy(hit -> assertThat(hit).startsWith("journal.ndjson"));
    clock.advance(Duration.ofMinutes(5));
    try (var reopened = new Opened()) {
      var memory = reopened.memory;
      assertJordanHidden(memory);
      assertRileyIntact(memory);
      var again = memory.erasureStatus("acme", "DSAR-317").orElseThrow();
      assertThat(again.purgeStatus()).isEqualTo(PurgeStatus.PENDING);
      assertThat(again.purgeDeadline()).isEqualTo(clock.instant().plus(Duration.ofHours(24)));

      memory.purgePending();

      assertThat(erasedOnDisk()).isEmpty();
      assertKeptOnDisk();
      assertThat(status(memory)).isEqualTo(PurgeStatus.PURGED);
    }
  }

  /**
   * The guard decides by the epoch the store stamped, not by any timestamp: a record replayed into
   * the erased segment after the erasure with a transaction time a month earlier, and a record
   * written after the clock was stepped back past the erasure, both survive a restart.
   */
  @Test
  void aBackdatedRecordAndAClockSteppedBackDoNotFoolTheRestoreGuard() {
    try (var opened = new Opened()) {
      var memory = opened.memory;
      writeBoth(memory);
      memory.erase(JORDAN_SELF, JORDAN, "DSAR-317");
      memory.remember(
          JORDAN_SELF,
          record(
              JORDAN,
              "replayed",
              "Replayed with an old date",
              "jordan",
              T0.minus(Duration.ofDays(30))));
      clock.advance(Duration.ofDays(-2));
      memory.remember(
          JORDAN_SELF,
          record(memory, JORDAN, "stepped", "Written on a clock stepped back", "jordan"));
      memory.purgePending();
    }
    try (var reopened = new Opened()) {
      assertThat(reopened.memory.engine().records(JORDAN))
          .extracting(MemoryRecord::content)
          .containsExactlyInAnyOrder(
              "Replayed with an old date", "Written on a clock stepped back");
      assertThat(status(reopened.memory)).isEqualTo(PurgeStatus.PURGED);
    }
  }

  /**
   * Write-ahead: the pending ledger entry and the new epoch are durable before the deletions. A
   * crash right after them (simulated by beginning the erasure and closing without deleting) leaves
   * the obligation: on start the guard deletes everything stamped below the epoch, and the pass
   * purges it.
   */
  @Test
  void aCrashBetweenTheWriteAheadEntryAndTheDeletionsLeavesTheObligation() {
    try (var opened = new Opened()) {
      writeBoth(opened.memory);
      opened.memory.engine().beginErasure(JORDAN, "DSAR-317", clock.instant(), "jordan");
      // Crash: nothing deleted, but the epoch is open, so nothing below it is readable already.
      assertThat(opened.memory.engine().records(JORDAN)).isEmpty();
      assertThat(opened.memory.session(JORDAN_SELF, JORDAN.withSession("chat-1"))).isEmpty();
      assertThat(erasedOnDisk()).containsKey(ERASED_MEMORY);
    }
    try (var reopened = new Opened()) {
      var memory = reopened.memory;
      assertThat(memory.engine().records(JORDAN)).isEmpty();
      assertThat(memory.sessions().listSessions(JORDAN)).isEmpty();
      assertThat(status(memory)).isEqualTo(PurgeStatus.PENDING);
      assertRileyIntact(memory);

      memory.purgePending();

      assertThat(erasedOnDisk()).doesNotContainKeys(ERASED_MEMORY, ERASED_TURN, ERASED_STAGED);
      assertThat(status(memory)).isEqualTo(PurgeStatus.PURGED);
    }
  }

  @Test
  void theRestoreGuardKeepsWhatTheSegmentGainedAfterItsErasure() {
    try (var opened = new Opened()) {
      writeBoth(opened.memory);
      opened.memory.erase(JORDAN_SELF, JORDAN, "DSAR-317");
      opened.memory.remember(
          JORDAN_SELF,
          record(opened.memory, JORDAN, "after", "Written after the erasure", "jordan"));
      opened.memory.append(
          JORDAN_SELF,
          JORDAN.withSession("chat-2"),
          MemoryMessage.user("A later turn", clock.instant()));
    }
    try (var reopened = new Opened()) {
      assertThat(reopened.memory.engine().records(JORDAN))
          .extracting(MemoryRecord::content)
          .containsExactly("Written after the erasure");
      assertThat(reopened.memory.sessions().listSessions(JORDAN)).containsExactly("chat-2");
      assertThat(status(reopened.memory)).isEqualTo(PurgeStatus.PENDING);
    }
  }

  /**
   * The pass does not hold the store's write lock, and each log and the journal compact
   * copy-on-write: writes made on another thread between a rewrite's snapshot and its swap, in the
   * memory log, the session log and the journal, complete without waiting and survive the swap and
   * a restart, while the erased bytes are gone.
   */
  @Test
  void writesBetweenSnapshotAndSwapCompleteAndSurvive() throws Exception {
    var writer = Executors.newSingleThreadExecutor();
    try (var opened = new Opened()) {
      var memory = opened.memory;
      writeBoth(memory);
      memory.erase(JORDAN_SELF, JORDAN, "DSAR-317");
      var landed = new ArrayList<String>();
      Runnable rememberMidSwap =
          () ->
              runOn(
                  writer,
                  () -> {
                    memory.remember(
                        RILEY_SELF,
                        record(memory, RILEY, "mid-log", "Remembered mid-compaction", "Riley"));
                    landed.add("memories");
                  });
      Runnable appendMidSwap =
          () ->
              runOn(
                  writer,
                  () -> {
                    memory.append(
                        RILEY_SELF,
                        RILEY.withSession("chat-2"),
                        MemoryMessage.user("Appended mid-compaction", memory.now()));
                    landed.add("sessions");
                  });
      Runnable journalMidSwap =
          () ->
              runOn(
                  writer,
                  () -> {
                    memory.remember(
                        RILEY_SELF,
                        record(memory, RILEY, "mid-journal", "Journalled mid-rewrite", "Riley"));
                    landed.add("journal");
                  });
      opened.memories.compactionHooks(rememberMidSwap, () -> {});
      opened.sessions.compactionHooks(appendMidSwap, () -> {});
      opened.journal.purgeHooks(journalMidSwap);

      assertThat(memory.purgePending()).hasSize(1);

      assertThat(landed).containsExactlyInAnyOrder("memories", "sessions", "journal");
      assertThat(erasedOnDisk()).isEmpty();
      assertThat(memory.engine().journalEntries(RILEY).orElseThrow())
          .anySatisfy(entry -> assertThat(entry.recordId()).contains("mid-journal"));
    } finally {
      writer.shutdownNow();
    }
    try (var reopened = new Opened()) {
      assertThat(reopened.memory.engine().records(RILEY))
          .extracting(MemoryRecord::content)
          .contains(KEPT_MEMORY, "Remembered mid-compaction", "Journalled mid-rewrite");
      assertThat(reopened.memory.sessions().listSessions(RILEY)).contains("chat-2");
      assertThat(reopened.memory.engine().journalEntries(RILEY).orElseThrow())
          .anySatisfy(entry -> assertThat(entry.recordId()).contains("mid-journal"));
    }
  }

  private static void runOn(java.util.concurrent.ExecutorService thread, Runnable write) {
    try {
      thread.submit(write).get(10, TimeUnit.SECONDS);
    } catch (Exception e) {
      throw new AssertionError("a write waited for the purge pass", e);
    }
  }

  /**
   * One lock order: the purge lock before a segment's session exclusion. Erasing while holding the
   * exclusion would reverse it and could deadlock against a pass and another erasure, so it is
   * refused; deployment stores erase through {@code alsoErase} instead, inside the right order.
   */
  @Test
  @Timeout(60)
  void eraseInsideTheSegmentsExclusionIsRefusedAndConcurrentErasuresAndPassesFinish()
      throws Exception {
    try (var opened = new Opened()) {
      var memory = opened.memory;
      writeBoth(memory);
      assertThatThrownBy(
              () ->
                  memory
                      .sessions()
                      .exclusive(
                          JORDAN.segment(), () -> memory.erase(JORDAN_SELF, JORDAN, "DSAR-317")))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("lock order");

      var threads = Executors.newFixedThreadPool(3);
      try {
        var futures = new ArrayList<java.util.concurrent.Future<?>>();
        for (var i = 0; i < 20; i++) {
          var n = i;
          var scope = MemoryScope.of("acme", "u" + n);
          var who = Principal.user("u" + n, "acme");
          memory.remember(who, record(memory, scope, "m" + n, "memory " + n, "u" + n));
          futures.add(
              threads.submit(
                  () ->
                      memory.erase(
                          who,
                          scope,
                          "R" + n,
                          // The old controller's pattern, now inside the erasure's order.
                          begun -> memory.sessions().exclusive(scope.segment(), () -> null))));
          futures.add(threads.submit(memory::purgePending));
        }
        for (var future : futures) {
          try {
            future.get(30, TimeUnit.SECONDS);
          } catch (java.util.concurrent.TimeoutException deadlocked) {
            throw new AssertionError("an erasure or a pass did not finish: deadlock", deadlocked);
          }
        }
      } finally {
        threads.shutdownNow();
      }
    }
  }

  /**
   * An erasure never waits for a pass. A pass works on the erasures pending when it started; one
   * that arrives while it runs does its immediate step (epoch, hide, write-ahead entry) at once,
   * stays pending through that pass, and is purged by the next one.
   */
  @Test
  @Timeout(60)
  void anErasureDuringARunningPassReturnsAtOnceAndIsPurgedOnlyByTheNextPass() throws Exception {
    try (var opened = new Opened()) {
      var memory = opened.memory;
      writeBoth(memory);
      memory.erase(JORDAN_SELF, JORDAN, "DSAR-317");
      var inPass = new java.util.concurrent.CountDownLatch(1);
      var release = new java.util.concurrent.CountDownLatch(1);
      var slowed = new AtomicBoolean(true);
      memory
          .erasurePurge()
          .addStep(
              "slow",
              () -> {
                if (slowed.get()) {
                  inPass.countDown();
                  try {
                    release.await(30, TimeUnit.SECONDS);
                  } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                  }
                }
              });
      var pass = Executors.newSingleThreadExecutor();
      try {
        var running = pass.submit(memory::purgePending);
        inPass.await();

        var started = System.nanoTime();
        var rileyErasure = memory.erase(RILEY_SELF, RILEY, "DSAR-RILEY");
        var took = Duration.ofNanos(System.nanoTime() - started);

        assertThat(took).as("the erasure waited for the pass").isLessThan(Duration.ofSeconds(1));
        assertThat(rileyErasure.purgeStatus()).isEqualTo(PurgeStatus.PENDING);
        assertThat(memory.engine().records(RILEY)).isEmpty();
        release.countDown();
        var purgedByFirst = running.get(30, TimeUnit.SECONDS);

        assertThat(purgedByFirst)
            .extracting(certificate -> certificate.requestId())
            .containsExactly("DSAR-317");
        assertThat(memory.erasureStatus("acme", "DSAR-RILEY").orElseThrow().purgeStatus())
            .isEqualTo(PurgeStatus.PENDING);
        assertThat(DiskScan.find(directory, KEPT_MEMORY))
            .as("the pass did not reach the erasure that arrived after it started")
            .isNotEmpty();

        slowed.set(false);
        assertThat(memory.purgePending())
            .extracting(certificate -> certificate.requestId())
            .containsExactly("DSAR-RILEY");
        assertThat(memory.erasureStatus("acme", "DSAR-RILEY").orElseThrow().purgeStatus())
            .isEqualTo(PurgeStatus.PURGED);
        for (var text : List.of(ERASED_MEMORY, KEPT_MEMORY, KEPT_TURN, KEPT_STAGED)) {
          assertThat(DiskScan.find(directory, text)).as(text).isEmpty();
        }
      } finally {
        release.countDown();
        pass.shutdownNow();
      }
    }
  }

  /**
   * An erasure inside each rewrite: between the memory log's snapshot and swap, between the
   * journal's, and between the session log's. Each returns at once, is not resurrected, stays
   * pending through that pass (whatever the rewrite happened to see), and is purged by the next;
   * the erasure the pass snapshotted is purged by it.
   */
  @Test
  @Timeout(60)
  void anErasureInsideEachRewriteStaysPendingAndIsPurgedByTheNextPass() throws Exception {
    try (var opened = new Opened()) {
      var memory = opened.memory;
      writeBoth(memory);
      var during = new LinkedHashMap<String, MemoryScope>();
      for (var name : List.of("in-log", "in-journal", "in-sessions")) {
        var scope = MemoryScope.of("acme", name);
        var who = Principal.user(name, "acme");
        write(
            memory,
            who,
            scope,
            name + " Marrowfield64 memory",
            name + "-subj",
            name + " turn",
            name + " staged");
        during.put(name, scope);
      }
      memory.erase(JORDAN_SELF, JORDAN, "DSAR-317");
      Runnable inLog = () -> erasesAtOnce(memory, during.get("in-log"), "DSAR-in-log");
      Runnable inJournal = () -> erasesAtOnce(memory, during.get("in-journal"), "DSAR-in-journal");
      Runnable inSessions =
          () -> erasesAtOnce(memory, during.get("in-sessions"), "DSAR-in-sessions");
      opened.memories.compactionHooks(inLog, () -> {});
      opened.journal.purgeHooks(inJournal);
      opened.sessions.compactionHooks(inSessions, () -> {});

      assertThat(memory.purgePending())
          .extracting(certificate -> certificate.requestId())
          .containsExactly("DSAR-317");

      opened.memories.compactionHooks(() -> {}, () -> {});
      opened.journal.purgeHooks(() -> {});
      opened.sessions.compactionHooks(() -> {}, () -> {});
      for (var name : during.keySet()) {
        var scope = during.get(name);
        assertThat(memory.erasureStatus("acme", "DSAR-" + name).orElseThrow().purgeStatus())
            .as(name)
            .isEqualTo(PurgeStatus.PENDING);
        assertThat(memory.engine().records(scope)).as(name + " resurrected").isEmpty();
        assertThat(memory.sessions().listSessions(scope)).as(name).isEmpty();
        assertThat(memory.engine().journalEntries(scope).orElseThrow())
            .as(name)
            .allSatisfy(entry -> assertThat(entry.outcome().name()).isEqualTo("EXCISED"));
      }

      assertThat(memory.purgePending()).hasSize(3);

      for (var name : during.keySet()) {
        assertThat(memory.erasureStatus("acme", "DSAR-" + name).orElseThrow().purgeStatus())
            .isEqualTo(PurgeStatus.PURGED);
        for (var text :
            List.of(
                name + " Marrowfield64 memory", name + "-subj", name + " turn", name + " staged")) {
          assertThat(DiskScan.find(directory, text)).as(text).isEmpty();
        }
      }
      assertThat(erasedOnDisk()).isEmpty();
      assertRileyIntact(memory);
    }
  }

  /**
   * Erases on another thread and waits at most a second for it: run from inside a pass's hook, a
   * same-thread call could not show that the erasure does not wait for the pass.
   */
  private static void erasesAtOnce(Memory memory, MemoryScope scope, String requestId) {
    var thread = Executors.newSingleThreadExecutor();
    try {
      var certificate =
          thread
              .submit(() -> memory.erase(Principal.user(scope.scopeId(), "acme"), scope, requestId))
              .get(1, TimeUnit.SECONDS);
      assertThat(certificate.purgeStatus()).isEqualTo(PurgeStatus.PENDING);
    } catch (java.util.concurrent.TimeoutException waited) {
      throw new AssertionError("the erasure waited for the pass", waited);
    } catch (Exception e) {
      throw new AssertionError(e);
    } finally {
      thread.shutdownNow();
    }
  }

  /**
   * The pass records purged only what it snapshotted and only if it is unchanged: an entry made
   * pending again while the pass ran (by the restore guard) is left pending.
   */
  @Test
  void anEntryChangedDuringThePassIsNotRecordedPurged() {
    try (var opened = new Opened()) {
      var memory = opened.memory;
      writeBoth(memory);
      var begun = memory.erase(JORDAN_SELF, JORDAN, "DSAR-317");
      var later = begun.purgeDeadline().plus(Duration.ofHours(5));
      memory
          .erasurePurge()
          .addStep(
              "guard flips it",
              () ->
                  memory
                      .engine()
                      .erasureLedger()
                      .record(
                          new com.integrallis.memory.api.erasure.ErasureCertificate(
                              begun.segment(),
                              begun.requestId(),
                              begun.erasedAt(),
                              begun.recordsErased(),
                              begun.method(),
                              begun.issuedBy(),
                              begun.journalEntriesRedacted(),
                              PurgeStatus.PENDING,
                              later,
                              java.util.Optional.empty(),
                              begun.segmentEpoch(),
                              begun.journalRedactable())));

      assertThat(memory.purgePending()).isEmpty();

      var status = memory.erasureStatus("acme", "DSAR-317").orElseThrow();
      assertThat(status.purgeStatus()).isEqualTo(PurgeStatus.PENDING);
      assertThat(status.purgeDeadline()).isEqualTo(later);
    }
  }

  /** A segment's second life, written after its first erasure was purged. */
  private void secondLife(Memory memory) {
    memory.remember(
        JORDAN_SELF, record(memory, JORDAN, "m1", "first life Ravenmoor11", "Lifeonesubj"));
    memory.erase(JORDAN_SELF, JORDAN, "E1");
    memory.purgePending();
    clock.advance(Duration.ofMinutes(1));
    memory.remember(
        JORDAN_SELF, record(memory, JORDAN, "m2", "second life Kestrelvane42", "Kestrelsubj"));
    clock.advance(Duration.ofMinutes(1));
  }

  private PurgeStatus status(Memory memory, String requestId) {
    return memory.erasureStatus("acme", requestId).orElseThrow().purgeStatus();
  }

  /**
   * The journal is restored from a backup taken between a segment's first and second erasures. Its
   * second-life lines are newer than the first erasure's EXCISED line, so a rule keyed off the last
   * EXCISED line keeps them; by epoch they predate the second erasure, so attaching the journal
   * removes them at once.
   */
  @Test
  void aJournalRestoredFromBetweenTwoErasuresLosesTheSecondLife() throws Exception {
    var backup = directory.resolve("journal.backup");
    try (var opened = new Opened()) {
      secondLife(opened.memory);
      assertThat(DiskScan.find(directory, "Kestrelsubj")).isNotEmpty();
      Files.copy(directory.resolve("journal.ndjson"), backup);
      opened.memory.erase(JORDAN_SELF, JORDAN, "E2");
      opened.memory.purgePending();
      assertThat(status(opened.memory, "E2")).isEqualTo(PurgeStatus.PURGED);
    }
    Files.move(backup, directory.resolve("journal.ndjson"), StandardCopyOption.REPLACE_EXISTING);
    try (var reopened = new Opened()) {
      var memory = reopened.memory;
      assertThat(memory.engine().journalEntries(JORDAN).orElseThrow())
          .noneMatch(entry -> entry.subject().orElse("").contains("Kestrel"));
      // Re-applied as the journal is attached (#317): the restored lines leave the file at once,
      // so the erasure needs no further pass and stays certified.
      assertThat(DiskScan.find(directory, "Kestrelsubj")).isEmpty();
      assertThat(DiskScan.find(directory, "Lifeonesubj")).isEmpty();
      assertThat(status(memory, "E2")).isEqualTo(PurgeStatus.PURGED);
    }
  }

  /**
   * A crash between a second erasure's write-ahead entry and its deletions: the journal holds no
   * EXCISED line for the second erasure, only the first one's, before the second life. By epoch the
   * second life predates the second erasure: on start it is hidden and deleted, and purged.
   */
  @Test
  void aCrashBetweenASecondErasuresWriteAheadAndItsDeletionsIsRolledForward() {
    try (var opened = new Opened()) {
      secondLife(opened.memory);
      opened.memory.engine().beginErasure(JORDAN, "E2", clock.instant(), "jordan");
      assertThat(status(opened.memory, "E2")).isEqualTo(PurgeStatus.BEGUN);
    }
    try (var reopened = new Opened()) {
      var memory = reopened.memory;
      assertThat(memory.engine().records(JORDAN)).isEmpty();
      assertThat(memory.engine().journalEntries(JORDAN).orElseThrow())
          .noneMatch(entry -> entry.subject().orElse("").contains("Kestrel"));
      assertThat(status(memory, "E2")).isEqualTo(PurgeStatus.PENDING);

      memory.purgePending();

      assertThat(status(memory, "E2")).isEqualTo(PurgeStatus.PURGED);
      assertThat(DiskScan.find(directory, "Kestrel")).isEmpty();
    }
  }

  /**
   * An erasure that throws in its immediate step stays BEGUN: no pass snapshots it, so it is never
   * certified while its data is live. The caller sees the error. A retry of the request rolls it
   * forward; so does the next start.
   */
  @Test
  void anErasureThatFailsInAnyStageIsNeverCertifiedAndIsRolledForward() {
    record Stage(
        String name,
        java.util.function.Consumer<Opened> arm,
        java.util.function.Consumer<Opened> disarm) {}
    var stages =
        List.of(
            new Stage("deployment store (alsoErase)", o -> {}, o -> {}),
            new Stage(
                "sessions",
                o -> o.failingSessions.failDeletes.set(true),
                o -> o.failingSessions.failDeletes.set(false)),
            new Stage(
                "long-term store",
                o -> o.failingMemories.failDeletes.set(true),
                o -> o.failingMemories.failDeletes.set(false)));
    var n = 0;
    for (var stage : stages) {
      n++;
      var scope = MemoryScope.of("acme", "fail-" + n);
      var who = Principal.user("fail-" + n, "acme");
      var secret = "Thornbury" + n + " keeps the vault key";
      var requestId = "F" + n;
      try (var opened = new Opened()) {
        var memory = opened.memory;
        write(memory, who, scope, secret, "fail-subj-" + n, "fail turn " + n, "fail staged " + n);
        stage.arm().accept(opened);
        java.util.function.Consumer<com.integrallis.memory.api.erasure.ErasureCertificate> also =
            n == 1
                ? begun -> {
                  throw new java.io.UncheckedIOException(new java.io.IOException("disk error"));
                }
                : begun -> {};
        assertThatThrownBy(() -> memory.erase(who, scope, requestId, also))
            .as(stage.name())
            .isInstanceOf(RuntimeException.class);
        stage.disarm().accept(opened);

        assertThat(status(memory, requestId)).as(stage.name()).isEqualTo(PurgeStatus.BEGUN);

        // A pass never certifies it over live data: it rolls it forward first (deleting by epoch
        // in every store), and only then purges and certifies it.
        memory.purgePending();
        assertThat(memory.engine().records(scope)).as(stage.name()).isEmpty();
        assertThat(memory.erasurePurge().entries())
            .filteredOn(entry -> entry.requestId().equals(requestId))
            .allSatisfy(entry -> assertThat(entry.purgeStatus()).isEqualTo(PurgeStatus.PURGED));
        assertThat(DiskScan.find(directory, secret)).as(stage.name()).isEmpty();
      }
    }
    // And a failed erasure left as it is is rolled forward by the next start.
    var scope = MemoryScope.of("acme", "fail-restart");
    var who = Principal.user("fail-restart", "acme");
    try (var opened = new Opened()) {
      write(opened.memory, who, scope, "Ashgrove77 secret", "fail-subj-r", "turn r", "staged r");
      assertThatThrownBy(
              () ->
                  opened.memory.erase(
                      who,
                      scope,
                      "FR",
                      begun -> {
                        throw new IllegalStateException("receipts could not be deleted");
                      }))
          .isInstanceOf(IllegalStateException.class);
      assertThat(status(opened.memory, "FR")).isEqualTo(PurgeStatus.BEGUN);
    }
    try (var reopened = new Opened()) {
      assertThat(reopened.memory.engine().records(scope)).isEmpty();
      assertThat(status(reopened.memory, "FR")).isEqualTo(PurgeStatus.PENDING);
      reopened.memory.purgePending();
      assertThat(status(reopened.memory, "FR")).isEqualTo(PurgeStatus.PURGED);
      assertThat(DiskScan.find(directory, "Ashgrove77")).isEmpty();
    }
  }

  /** {@code resume()} takes the pass lock: it waits for a running pass and never runs alongside. */
  @Test
  @Timeout(60)
  void resumeWaitsForARunningPass() throws Exception {
    try (var opened = new Opened()) {
      var memory = opened.memory;
      writeBoth(memory);
      memory.erase(JORDAN_SELF, JORDAN, "DSAR-317");
      var inPass = new java.util.concurrent.CountDownLatch(1);
      var release = new java.util.concurrent.CountDownLatch(1);
      memory
          .erasurePurge()
          .addStep(
              "held",
              () -> {
                inPass.countDown();
                try {
                  release.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                }
              });
      var threads = Executors.newFixedThreadPool(2);
      try {
        var pass = threads.submit(memory::purgePending);
        inPass.await();
        var resume = threads.submit(() -> memory.erasurePurge().resume());
        Thread.sleep(500);
        assertThat(resume.isDone()).as("resume ran alongside the pass").isFalse();
        release.countDown();
        pass.get(30, TimeUnit.SECONDS);
        resume.get(30, TimeUnit.SECONDS);
      } finally {
        release.countDown();
        threads.shutdownNow();
      }
    }
  }

  /**
   * A segment in the pass's snapshot is used again and erased again while the journal is being
   * rewritten: the second life's lines are hidden at once, kept hidden after the pass (the
   * segment's redaction outlives the rewrite that could not judge them), and removed by the next.
   */
  @Test
  void aSnapshottedSegmentErasedAgainMidJournalRewriteIsPurgedByTheNextPass() throws Exception {
    try (var opened = new Opened()) {
      var memory = opened.memory;
      memory.remember(
          JORDAN_SELF, record(memory, JORDAN, "m1", "first life Ravenmoor11", "Lifeonesubj"));
      memory.erase(JORDAN_SELF, JORDAN, "E1");
      clock.advance(Duration.ofMinutes(1));
      opened.journal.purgeHooks(
          () -> {
            var thread = Executors.newSingleThreadExecutor();
            try {
              thread
                  .submit(
                      () -> {
                        memory.remember(
                            JORDAN_SELF,
                            record(
                                memory, JORDAN, "m2", "second life Kestrelvane42", "Kestrelsubj"));
                        memory.erase(JORDAN_SELF, JORDAN, "E2");
                      })
                  .get(5, TimeUnit.SECONDS);
            } catch (Exception e) {
              throw new AssertionError(e);
            } finally {
              thread.shutdownNow();
            }
          });

      assertThat(memory.purgePending())
          .extracting(certificate -> certificate.requestId())
          .containsExactly("E1");
      opened.journal.purgeHooks(() -> {});

      assertThat(status(memory, "E2")).isEqualTo(PurgeStatus.PENDING);
      assertThat(memory.engine().journalEntries(JORDAN).orElseThrow())
          .noneMatch(entry -> entry.subject().orElse("").contains("Kestrel"));
      memory.purgePending();
      assertThat(status(memory, "E2")).isEqualTo(PurgeStatus.PURGED);
      assertThat(DiskScan.find(directory, "Kestrelsubj")).isEmpty();
      assertThat(DiskScan.find(directory, "Lifeonesubj")).isEmpty();
    }
  }

  private boolean journalNames(Memory memory, MemoryScope scope, String text) {
    return memory.engine().journalEntries(scope).orElseThrow().stream()
        .anyMatch(entry -> entry.subject().orElse("").contains(text));
  }

  /**
   * The data files are restored from a backup taken before the first erasure while the journal,
   * kept elsewhere, is current: the store's epoch and the ledger roll back, the journal's do not.
   * The next erasure must open an epoch above every one the journal stamped, or its redaction would
   * keep the second life's lines.
   */
  @Test
  void anEpochIsNeverHandedOutTwiceWhenTheStoreIsRestoredButTheJournalIsNot() throws Exception {
    var backup = directory.resolve("backup");
    Files.createDirectories(backup);
    var dataFiles = List.of("memories.log", "sessions.log", "attachments.log", "erasures.log");
    try (var opened = new Opened()) {
      opened.memory.remember(
          JORDAN_SELF,
          record(opened.memory, JORDAN, "m1", "first life Ravenmoor11", "Lifeonesubj"));
    }
    for (var name : dataFiles) {
      if (Files.exists(directory.resolve(name))) {
        Files.copy(directory.resolve(name), backup.resolve(name));
      }
    }
    try (var opened = new Opened()) {
      opened.memory.erase(JORDAN_SELF, JORDAN, "E1");
      opened.memory.purgePending();
      clock.advance(Duration.ofMinutes(1));
      opened.memory.remember(
          JORDAN_SELF,
          record(opened.memory, JORDAN, "m2", "second life Kestrelvane42", "Kestrelsubj"));
    }
    for (var name : dataFiles) {
      Files.deleteIfExists(directory.resolve(name));
      if (Files.exists(backup.resolve(name))) {
        Files.copy(backup.resolve(name), directory.resolve(name));
      }
    }
    try (var files = Files.walk(backup)) {
      files.sorted(java.util.Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
    }
    try (var reopened = new Opened()) {
      var memory = reopened.memory;
      var second = memory.erase(JORDAN_SELF, JORDAN, "E2");
      assertThat(second.segmentEpoch()).as("above the journal's epoch 1").isEqualTo(2);
      memory.purgePending();
      assertThat(journalNames(memory, JORDAN, "Kestrel")).isFalse();
      assertThat(DiskScan.find(directory, "Kestrelsubj")).isEmpty();
      assertThat(DiskScan.find(directory, "Lifeonesubj")).isEmpty();
    }
  }

  /**
   * Persistence off with a journal file (memory-server without a data directory and with an audit
   * journal): the store and the ledger are in memory and gone at restart; the journal remembers the
   * epochs it stamped, and the next erasure opens one above them.
   */
  @Test
  void anEpochIsNeverHandedOutTwiceWithTheJournalPersistedAndTheStoreInMemory() throws Exception {
    var journalFile = directory.resolve("journal.ndjson");
    var first = AdmissionJournal.toFile(journalFile);
    try (var memory =
        Memory.builder()
            .embedder(EMBEDDER)
            .clock(clock)
            .admissionJournal(first)
            .purgeScheduling(false)
            .build()) {
      memory.remember(
          JORDAN_SELF, record(memory, JORDAN, "m1", "first life Ravenmoor11", "Lifeonesubj"));
      memory.erase(JORDAN_SELF, JORDAN, "E1");
      memory.purgePending();
      clock.advance(Duration.ofMinutes(1));
      memory.remember(
          JORDAN_SELF, record(memory, JORDAN, "m2", "second life Kestrelvane42", "Kestrelsubj"));
    } finally {
      first.close();
    }
    var second = AdmissionJournal.toFile(journalFile);
    try (var memory =
        Memory.builder()
            .embedder(EMBEDDER)
            .clock(clock)
            .admissionJournal(second)
            .purgeScheduling(false)
            .build()) {
      memory.remember(JORDAN_SELF, record(memory, JORDAN, "m3", "third Pellucid9", "Pellsubj"));
      var certificate = memory.erase(JORDAN_SELF, JORDAN, "E2");
      assertThat(certificate.segmentEpoch()).isEqualTo(2);
      memory.purgePending();
      assertThat(journalNames(memory, JORDAN, "Kestrel")).isFalse();
      assertThat(journalNames(memory, JORDAN, "Pell")).isFalse();
      assertThat(DiskScan.find(directory, "Kestrelsubj")).isEmpty();
    } finally {
      second.close();
    }
  }

  /**
   * The erasure's epoch is opened at the write-ahead step, before any deletion: a write that races
   * the erasure after that is stamped at the new epoch and kept everywhere, its record and its
   * journal line together; the life before it is erased everywhere. Raced in the deployment stage
   * ({@code alsoErase}, after the epoch rose) and right after the erasure returns.
   */
  @Test
  void aWriteRacingTheErasureKeepsItsRecordAndItsJournalLineTogether() throws Exception {
    var writer = Executors.newSingleThreadExecutor();
    try (var opened = new Opened()) {
      var memory = opened.memory;
      memory.remember(
          JORDAN_SELF, record(memory, JORDAN, "m1", "first life Ravenmoor11", "Lifeonesubj"));
      memory.erase(
          JORDAN_SELF,
          JORDAN,
          "E1",
          begun -> {
            try {
              writer
                  .submit(
                      () ->
                          memory.remember(
                              JORDAN_SELF,
                              record(memory, JORDAN, "m2", "racing Kestrelvane42", "Kestrelsubj")))
                  .get(10, TimeUnit.SECONDS);
            } catch (Exception e) {
              throw new AssertionError(e);
            }
          });
      var after =
          writer
              .submit(
                  () ->
                      memory.remember(
                          JORDAN_SELF, record(memory, JORDAN, "m3", "after Pellucid9", "Pellsubj")))
              .get(10, TimeUnit.SECONDS);
      assertThat(after).isNotNull();

      var ids = memory.engine().records(JORDAN).stream().map(MemoryRecord::id).toList();
      assertThat(ids).containsExactlyInAnyOrder("m2", "m3");
      assertThat(journalNames(memory, JORDAN, "Kestrel")).as("the racing write's line").isTrue();
      assertThat(journalNames(memory, JORDAN, "Pellsubj")).as("the later write's line").isTrue();
      assertThat(journalNames(memory, JORDAN, "Lifeonesubj")).as("the erased life").isFalse();
      memory.purgePending();
      assertThat(DiskScan.find(directory, "Lifeonesubj")).isEmpty();
      assertThat(DiskScan.find(directory, "Ravenmoor11")).isEmpty();
      assertThat(DiskScan.find(directory, "Kestrelvane42")).isNotEmpty();
      assertThat(DiskScan.find(directory, "Pellucid9")).isNotEmpty();
    } finally {
      writer.shutdownNow();
    }
  }

  /**
   * A failed erasure left alone: the scheduler's pass rolls it forward in the background (here a
   * pass run past its deadline), with a certificate that says what it actually removed, purges it
   * in the same pass, and marks it late.
   */
  @Test
  void aBegunErasureIsRolledForwardByThePassWithATruthfulCertificate() {
    try (var opened = new Opened()) {
      var memory = opened.memory;
      memory.remember(
          JORDAN_SELF, record(memory, JORDAN, "m1", "Ravenmoor11 vault key", "Ravensubj"));
      memory.remember(
          JORDAN_SELF, record(memory, JORDAN, "m2", "Ravenmoor12 second", "Ravensubj2"));
      assertThatThrownBy(
              () ->
                  memory.erase(
                      JORDAN_SELF,
                      JORDAN,
                      "E1",
                      begun -> {
                        throw new IllegalStateException("receipts could not be deleted");
                      }))
          .hasMessageContaining("receipts");
      assertThat(status(memory, "E1")).isEqualTo(PurgeStatus.BEGUN);

      clock.advance(Duration.ofDays(40));
      memory.purgePending();

      var certificate = memory.erasureStatus("acme", "E1").orElseThrow();
      assertThat(certificate.purgeStatus()).isEqualTo(PurgeStatus.PURGED);
      assertThat(certificate.recordsErased()).isEqualTo(2);
      assertThat(certificate.complete()).isTrue();
      assertThat(certificate.journalEntriesRedacted()).isPresent();
      assertThat(certificate.purgedLate()).isTrue();
      assertThat(memory.engine().records(JORDAN)).isEmpty();
      assertThat(DiskScan.find(directory, "Ravenmoor")).isEmpty();
      assertThat(DiskScan.find(directory, "Ravensubj")).isEmpty();
    }
  }

  /** The roll-forward certificates on retry and on restart say what was actually removed. */
  @Test
  void aRolledForwardCertificateSaysWhatWasRemovedOnRetryAndOnRestart() {
    try (var opened = new Opened()) {
      var memory = opened.memory;
      memory.remember(
          JORDAN_SELF, record(memory, JORDAN, "m1", "Ravenmoor11 vault key", "Ravensubj"));
      memory.remember(
          JORDAN_SELF, record(memory, JORDAN, "m2", "Ravenmoor12 second", "Ravensubj2"));
      assertThatThrownBy(
              () ->
                  memory.erase(
                      JORDAN_SELF,
                      JORDAN,
                      "E1",
                      begun -> {
                        throw new IllegalStateException("disk error");
                      }))
          .isInstanceOf(IllegalStateException.class);
      clock.advance(Duration.ofSeconds(1));
      var retry = memory.erase(JORDAN_SELF, JORDAN, "E1");
      // A retry resumes the original operation; it must not create a second ledger entry.
      var matching =
          memory.erasurePurge().entries().stream()
              .filter(entry -> entry.requestId().equals("E1"))
              .toList();
      assertThat(matching).containsExactly(retry);
      var rolled = matching.getFirst();
      assertThat(rolled.purgeStatus()).isEqualTo(PurgeStatus.PENDING);
      assertThat(rolled.recordsErased()).isEqualTo(retry.recordsErased()).isEqualTo(2);
      assertThat(rolled.complete()).isTrue();
    }
    var scope = MemoryScope.of("acme", "restart");
    var who = Principal.user("restart", "acme");
    try (var opened = new Opened()) {
      opened.memory.remember(who, record(opened.memory, scope, "r1", "Ashgrove77 one", "Ashsubj"));
      opened.memory.remember(who, record(opened.memory, scope, "r2", "Ashgrove78 two", "Ashsubj2"));
      opened.memory.remember(
          who, record(opened.memory, scope, "r3", "Ashgrove79 three", "Ashsubj3"));
      assertThatThrownBy(
              () ->
                  opened.memory.erase(
                      who,
                      scope,
                      "R1",
                      begun -> {
                        throw new IllegalStateException("disk error");
                      }))
          .isInstanceOf(IllegalStateException.class);
    }
    try (var reopened = new Opened()) {
      var certificate = reopened.memory.erasureStatus("acme", "R1").orElseThrow();
      assertThat(certificate.purgeStatus()).isEqualTo(PurgeStatus.PENDING);
      assertThat(certificate.recordsErased()).isEqualTo(3);
      assertThat(certificate.complete()).isTrue();
      assertThat(certificate.journalEntriesRedacted()).isPresent();
    }
  }

  /**
   * An in-memory journal: a resume (the restore guard) after a purged erasure and the segment's
   * second life keeps that second life, journal lines and records alike.
   */
  @Test
  void aResumeKeepsTheSecondLifeWithAnInMemoryJournal() {
    var lines = java.util.Collections.synchronizedList(new ArrayList<AdmissionJournal.Entry>());
    try (var memory =
        Memory.builder()
            .embedder(EMBEDDER)
            .clock(clock)
            .admissionJournal(AdmissionJournal.inMemory(lines))
            .purgeScheduling(false)
            .build()) {
      memory.remember(
          JORDAN_SELF, record(memory, JORDAN, "m1", "first life Ravenmoor11", "Lifeonesubj"));
      memory.erase(JORDAN_SELF, JORDAN, "E1");
      memory.purgePending();
      memory.remember(
          JORDAN_SELF, record(memory, JORDAN, "m2", "second life Kestrelvane42", "Kestrelsubj"));

      memory.erasurePurge().resume();

      assertThat(journalNames(memory, JORDAN, "Kestrel")).isTrue();
      assertThat(journalNames(memory, JORDAN, "Lifeone")).isFalse();
      assertThat(memory.engine().records(JORDAN))
          .extracting(MemoryRecord::id)
          .containsExactly("m2");
      assertThat(status(memory, "E1")).isEqualTo(PurgeStatus.PURGED);
    }
  }

  /** A failure in the consolidation tier's stage leaves the erasure BEGUN, as any other stage. */
  @Test
  void aFailureInTheTierStageLeavesTheErasureBegun() {
    try (var opened = new Opened()) {
      var memory = opened.memory;
      memory.remember(
          JORDAN_SELF, record(memory, JORDAN, "m1", "Ravenmoor11 vault key", "Ravensubj"));
      // Held strongly for the whole test: the facade holds tiers weakly, and a tier the GC
      // collected would not run its stage at all.
      var tier =
          memory.consolidation(
              JORDAN_SELF, JORDAN, (texts, instruction) -> String.join(" ", texts), 2, 2);
      // The store's step lists the segment's records once; the tier's rebuild after it is next.
      assertThatThrownBy(
              () ->
                  memory.erase(
                      JORDAN_SELF,
                      JORDAN,
                      "T1",
                      begun -> opened.failingMemories.failRecordListing.set(2)))
          .hasMessageContaining("injected read error");
      opened.failingMemories.failRecordListing.set(0);
      assertThat(status(memory, "T1")).isEqualTo(PurgeStatus.BEGUN);
      assertThat(memory.erasurePurge().pending()).isEmpty();
      java.lang.ref.Reference.reachabilityFence(tier);
    }
  }

  /**
   * A write made after an erasure failed is at or above the erasure's epoch, which opened at the
   * write-ahead step: the roll-forward erases the life before the erasure and keeps the new write,
   * record and journal line, in memory and on disk.
   */
  @Test
  void aWriteAfterAFailedErasureSurvivesItsRollForward() throws Exception {
    try (var opened = new Opened()) {
      var memory = opened.memory;
      memory.remember(
          JORDAN_SELF, record(memory, JORDAN, "m1", "before erasure Ravenmoor11", "Ravensubj"));
      assertThatThrownBy(
              () ->
                  memory.erase(
                      JORDAN_SELF,
                      JORDAN,
                      "E1",
                      begun -> {
                        throw new IllegalStateException("receipts store unavailable");
                      }))
          .hasMessageContaining("unavailable");
      assertThat(memory.engine().erasureEpoch(JORDAN)).as("opened at write-ahead").isEqualTo(1);
      memory.remember(
          JORDAN_SELF,
          record(
              memory, JORDAN, "m3", "written after the failed erasure Quillfeather7", "Quillsubj"));

      memory.purgePending();

      assertThat(status(memory, "E1")).isEqualTo(PurgeStatus.PURGED);
      assertThat(memory.engine().records(JORDAN))
          .extracting(MemoryRecord::id)
          .containsExactly("m3");
      assertThat(journalNames(memory, JORDAN, "Quillsubj")).isTrue();
      assertThat(journalNames(memory, JORDAN, "Ravensubj")).isFalse();
      assertThat(DiskScan.find(directory, "Quillfeather7")).isNotEmpty();
      assertThat(DiskScan.find(directory, "Ravenmoor11")).isEmpty();
    }
  }

  /**
   * Kept dreaming proposals are stamped with the epoch they were dreamed under: a failed erasure's
   * roll-forward discards them as the normal path does, and a read hides them from the moment the
   * epoch rises.
   */
  @Test
  void aRolledForwardErasureLeavesNoDreamingProposal() {
    com.integrallis.memory.core.dreaming.DreamStage notes =
        new com.integrallis.memory.core.dreaming.DreamStage() {
          @Override
          public String name() {
            return "notes";
          }

          @Override
          public List<com.integrallis.memory.core.dreaming.Change> propose(
              com.integrallis.memory.core.dreaming.Generation generation,
              List<com.integrallis.memory.core.dreaming.Transcript> transcripts) {
            var source = generation.records().getFirst();
            var note =
                MemoryRecord.create(
                    "note-1",
                    JORDAN,
                    MemoryType.SEMANTIC.id(),
                    "pattern: " + source.content(),
                    Map.of(),
                    clock.instant());
            return List.of(
                com.integrallis.memory.core.dreaming.Change.add(
                    note,
                    com.integrallis.memory.core.dreaming.Deliberation.of(
                        "notes",
                        List.of(
                            new com.integrallis.memory.core.dreaming.Citation.RecordInput(
                                source.id(), source.contentHash())),
                        "pattern")));
          }
        };
    try (var memory =
        Memory.builder()
            .embedder(EMBEDDER)
            .clock(clock)
            .purgeScheduling(false)
            .dream(com.integrallis.memory.core.dreaming.Dream.staged(clock, List.of(notes)))
            .build()) {
      memory.remember(
          JORDAN_SELF, record(memory, JORDAN, "m1", "Ravenmoor11 vault key", "Ravensubj"));
      memory.dream(JORDAN_SELF, JORDAN);
      assertThat(memory.proposals(JORDAN_SELF, JORDAN).toString()).contains("Ravenmoor11");
      assertThatThrownBy(
              () ->
                  memory.erase(
                      JORDAN_SELF,
                      JORDAN,
                      "E1",
                      begun -> {
                        throw new IllegalStateException("receipts store unavailable");
                      }))
          .isInstanceOf(IllegalStateException.class);
      assertThat(memory.proposals(JORDAN_SELF, JORDAN)).as("hidden at once").isEmpty();

      memory.purgePending();

      assertThat(status(memory, "E1")).isEqualTo(PurgeStatus.PURGED);
      assertThat(memory.proposals(JORDAN_SELF, JORDAN)).isEmpty();
      assertThat(memory.engine().records(JORDAN)).isEmpty();
    }
  }

  /**
   * A roll-forward runs under its own segment's exclusion and the read side of the purge lock: an
   * erasure of another segment, issued while a slow roll-forward is running, returns at once.
   */
  @Test
  @Timeout(60)
  void anErasureOfAnotherSegmentNeverWaitsForARollForward() throws Exception {
    try (var opened = new Opened()) {
      var memory = opened.memory;
      writeBoth(memory);
      var inGuard = new java.util.concurrent.CountDownLatch(1);
      var release = new java.util.concurrent.CountDownLatch(1);
      memory
          .erasurePurge()
          .addRestoreGuard(
              certificate -> {
                if (certificate.segment().equals(JORDAN.segment())) {
                  inGuard.countDown();
                  try {
                    release.await(30, TimeUnit.SECONDS);
                  } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                  }
                }
                return 0;
              });
      assertThatThrownBy(
              () ->
                  memory.erase(
                      JORDAN_SELF,
                      JORDAN,
                      "E1",
                      begun -> {
                        throw new IllegalStateException("transient");
                      }))
          .isInstanceOf(IllegalStateException.class);
      var threads = Executors.newFixedThreadPool(2);
      try {
        var pass = threads.submit(memory::purgePending);
        inGuard.await();
        var other =
            threads.submit(() -> memory.erase(RILEY_SELF, RILEY, "E2")).get(1, TimeUnit.SECONDS);
        assertThat(other.purgeStatus()).isEqualTo(PurgeStatus.PENDING);
        release.countDown();
        pass.get(30, TimeUnit.SECONDS);
      } catch (java.util.concurrent.TimeoutException waited) {
        throw new AssertionError(
            "the erasure of another segment waited for a roll-forward", waited);
      } finally {
        release.countDown();
        threads.shutdownNow();
      }
    }
  }

  /** A journal that counts every read and every scan it is asked for. */
  static final class CountingJournal implements AdmissionJournal {
    final AdmissionJournal delegate;
    final java.util.concurrent.atomic.AtomicInteger reads =
        new java.util.concurrent.atomic.AtomicInteger();

    CountingJournal(AdmissionJournal delegate) {
      this.delegate = delegate;
    }

    @Override
    public void record(Entry entry) {
      delegate.record(entry);
    }

    @Override
    public java.util.Optional<List<Entry>> read() {
      reads.incrementAndGet();
      return delegate.read();
    }

    @Override
    public java.util.OptionalInt redact(String segment) {
      reads.incrementAndGet();
      return delegate.redact(segment);
    }

    @Override
    public java.util.OptionalInt redactBelow(String segment, long epoch) {
      reads.incrementAndGet();
      return delegate.redactBelow(segment, epoch);
    }

    @Override
    public java.util.OptionalInt redactAndRecord(
        String segment,
        long epoch,
        java.util.function.Function<java.util.OptionalInt, Entry> excision) {
      reads.incrementAndGet();
      return delegate.redactAndRecord(segment, epoch, excision);
    }

    @Override
    public java.util.OptionalInt purgeRedactions() {
      return delegate.purgeRedactions();
    }

    @Override
    public boolean canRedact() {
      return delegate.canRedact();
    }
  }

  /**
   * The erasure call does not read or scan the journal at all, however large it is and however many
   * other tenants it holds: the erased lines are hidden by an epoch lookup at read time, and the
   * scan that removes them is the purge pass's. Counted, not timed.
   */
  @Test
  void anErasureNeverReadsTheJournalHoweverLargeItIs() {
    var file = AdmissionJournal.toFile(directory.resolve("big.ndjson"));
    var counting = new CountingJournal(file);
    try (var memory =
        Memory.builder()
            .embedder(EMBEDDER)
            .clock(clock)
            .admissionJournal(counting)
            .purgeScheduling(false)
            .build()) {
      for (var i = 0; i < 2_000; i++) {
        var scope = MemoryScope.of("tenant-" + (i % 50), "user-" + i);
        memory.remember(
            Principal.user("user-" + i, "tenant-" + (i % 50)),
            record(memory, scope, "o-" + i, "other tenant memory " + i, "s" + i));
      }
      memory.remember(
          JORDAN_SELF, record(memory, JORDAN, "m1", "Ravenmoor11 vault key", "Ravensubj"));
      var before = counting.reads.get();

      memory.erase(JORDAN_SELF, JORDAN, "E1");

      assertThat(counting.reads.get() - before).as("journal reads in the erase call").isZero();
      assertThat(journalNames(memory, JORDAN, "Ravensubj")).isFalse();
    } finally {
      file.close();
    }
  }

  @Test
  @Timeout(60)
  void closeWaitsForARunningPass() throws Exception {
    var finished = new AtomicBoolean();
    var started = new java.util.concurrent.CountDownLatch(1);
    var opened = new Opened();
    writeBoth(opened.memory);
    opened.memory.erase(JORDAN_SELF, JORDAN, "DSAR-317");
    opened
        .memory
        .erasurePurge()
        .addStep(
            "slow",
            () -> {
              started.countDown();
              try {
                Thread.sleep(1_000);
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
              finished.set(true);
            });
    var pass = Executors.newSingleThreadExecutor();
    try {
      var running = pass.submit(opened.memory::purgePending);
      started.await();
      opened.close();
      assertThat(finished).as("the pass finished before the stores closed").isTrue();
      running.get(10, TimeUnit.SECONDS);
    } finally {
      pass.shutdownNow();
    }
  }

  @Test
  void aRequestIdIsUniqueWithinATenantAndStatusIsScopedByTenant() {
    try (var opened = new Opened()) {
      var memory = opened.memory;
      writeBoth(memory);
      memory.erase(JORDAN_SELF, JORDAN, "DSAR-317");
      // The same tenant cannot reuse the id for another segment.
      assertThatThrownBy(() -> memory.erase(RILEY_SELF, RILEY, "DSAR-317"))
          .isInstanceOf(MemoryStore.DuplicateErasureRequestException.class);
      // Another tenant can, and each tenant's lookup answers with its own erasure.
      var globex = MemoryScope.of("globex", "jordan");
      var globexJordan = Principal.user("jordan", "globex");
      memory.remember(globexJordan, record(memory, globex, "g", "globex memory", "jordan"));
      memory.erase(globexJordan, globex, "DSAR-317");
      assertThat(memory.erasureStatus("acme", "DSAR-317").orElseThrow().segment())
          .isEqualTo(JORDAN.segment());
      assertThat(memory.erasureStatus("globex", "DSAR-317").orElseThrow().segment())
          .isEqualTo(globex.segment());
      assertThat(memory.erasureStatus("initech", "DSAR-317")).isEmpty();
    }
  }

  @Test
  void thePurgeWindowIsConfigurableAndNeverMoreThanThirtyDays() {
    assertThatIllegalArgumentException()
        .isThrownBy(() -> Memory.builder().purgeWindow(Duration.ofDays(31)));
    assertThatIllegalArgumentException()
        .isThrownBy(() -> Memory.builder().purgeWindow(Duration.ZERO));
    try (var memory =
        Memory.builder()
            .embedder(EMBEDDER)
            .clock(clock)
            .purgeWindow(Duration.ofDays(30))
            .purgeScheduling(false)
            .build()) {
      var who = Principal.user("jordan", "acme");
      memory.remember(who, record(memory, JORDAN, "m", "something", "jordan"));
      var certificate = memory.erase(who, JORDAN, "DSAR-30");
      assertThat(certificate.purgeDeadline()).isEqualTo(T0.plus(Duration.ofDays(30)));
    }
  }
}
