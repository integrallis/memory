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
import org.junit.jupiter.api.Test;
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

  /** A clock the test moves. */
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

  /**
   * One open instance over the directory, with handles on the stores whose rewrites are counted.
   */
  private final class Opened implements AutoCloseable {
    final FileDocumentStore memories = new FileDocumentStore(directory.resolve("memories.log"));
    final FileDocumentStore sessions = new FileDocumentStore(directory.resolve("sessions.log"));
    final AdmissionJournal.FileJournal journal =
        AdmissionJournal.toFile(directory.resolve("journal.ndjson"));
    final Memory memory;

    Opened() {
      memory =
          Memory.builder()
              .embedder(EMBEDDER)
              .clock(clock)
              .documentStore(memories)
              .sessionStore(sessions)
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
      Memory memory, MemoryScope scope, String id, String text, String subject) {
    return MemoryRecord.create(
        id,
        scope,
        MemoryType.SEMANTIC.id(),
        text,
        Map.of("subject", subject, "predicate", "note", "authority", "HUMAN"),
        memory.now());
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
            memory.now());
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
   * moved further its staged memory is checked in the session store directly, expired or not.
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
      assertThat(certificate.journalEntriesRedacted()).isPresent();
      assertJordanHidden(memory);
      assertRileyIntact(memory);
      // Hidden, not yet purged: the bytes are still in the files, as the certificate says.
      assertThat(erasedOnDisk()).as("after erasure, before the pass").isNotEmpty();
      assertThat(memory.erasureStatus("DSAR-317").orElseThrow().purgeStatus())
          .isEqualTo(PurgeStatus.PENDING);

      clock.advance(Duration.ofHours(23));
      var purged = memory.erasurePurge().runNow();

      assertThat(purged).hasSize(1);
      assertThat(erasedOnDisk()).as("after the pass").isEmpty();
      assertKeptOnDisk();
      var status = memory.erasureStatus("DSAR-317").orElseThrow();
      assertThat(status.purgeStatus()).isEqualTo(PurgeStatus.PURGED);
      assertThat(status.purgedAt()).contains(T0.plus(Duration.ofHours(23)));
      assertThat(status.purgedLate()).isFalse();
      assertJordanHidden(memory);
    }
    try (var reopened = new Opened()) {
      assertRileyIntact(reopened.memory);
      assertJordanHidden(reopened.memory);
      assertThat(reopened.memory.erasureStatus("DSAR-317").orElseThrow().purgeStatus())
          .isEqualTo(PurgeStatus.PURGED);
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

      var purged = memory.erasurePurge().runNow();

      assertThat(purged).hasSize(25);
      assertThat(opened.memories.compactions()).isEqualTo(1);
      assertThat(opened.sessions.compactions()).isEqualTo(1);
      assertThat(opened.journal.rewrites()).isEqualTo(1);
      assertThat(memory.erasurePurge().passes()).isEqualTo(1);
      assertThat(memory.erasurePurge().pending()).isEmpty();
      // A pass with nothing pending rewrites nothing.
      assertThat(memory.erasurePurge().runNow()).isEmpty();
      assertThat(opened.memories.compactions()).isEqualTo(1);
    }
  }

  @Test
  void aCrashMidPurgeLosesNoPendingPurgeAndLeavesNoTornFile() throws Exception {
    try (var opened = new Opened()) {
      var memory = opened.memory;
      writeBoth(memory);
      memory.erase(JORDAN_SELF, JORDAN, "DSAR-317");
      // The pass dies after the built-in stores were rewritten and before the ledger records
      // anything purged, the way a crash at that point would stop it.
      memory
          .erasurePurge()
          .addStep(
              "crash",
              () -> {
                throw new IllegalStateException("simulated crash mid-purge");
              });

      assertThatThrownBy(() -> memory.erasurePurge().runNow())
          .hasMessageContaining("simulated crash");

      assertThat(memory.erasureStatus("DSAR-317").orElseThrow().purgeStatus())
          .isEqualTo(PurgeStatus.PENDING);
    }
    // No temporary file of a rewrite is left behind, and every file opens again.
    try (var files = Files.list(directory)) {
      assertThat(files.map(p -> p.getFileName().toString()))
          .noneMatch(name -> name.endsWith(".compact") || name.endsWith(".redacting"));
    }
    try (var reopened = new Opened()) {
      var memory = reopened.memory;
      assertRileyIntact(memory);
      assertJordanHidden(memory);
      assertThat(memory.erasurePurge().pending()).hasSize(1);

      memory.erasurePurge().runNow();

      assertThat(memory.erasureStatus("DSAR-317").orElseThrow().purgeStatus())
          .isEqualTo(PurgeStatus.PURGED);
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
      assertThat(reopened.memory.erasureStatus("DSAR-317").orElseThrow().purgeStatus())
          .isEqualTo(PurgeStatus.PENDING);
      assertJordanHidden(reopened.memory);
      assertThat(erasedOnDisk()).isNotEmpty();
    }
    // Restarted after it: purged on start, and marked late.
    clock.advance(Duration.ofHours(23));
    try (var reopened = new Opened()) {
      var status = reopened.memory.erasureStatus("DSAR-317").orElseThrow();
      assertThat(status.purgeStatus()).isEqualTo(PurgeStatus.PURGED);
      assertThat(status.purgedLate()).isTrue();
      assertThat(status.purgedAt()).contains(T0.plus(Duration.ofHours(25)));
      assertThat(erasedOnDisk()).isEmpty();
      assertRileyIntact(reopened.memory);
    }
  }

  @Test
  void aRestoredBackupHoldingAnErasedSegmentIsErasedAgainOnOpen() throws Exception {
    var backup = directory.resolve("backup");
    Files.createDirectories(backup);
    try (var opened = new Opened()) {
      writeBoth(opened.memory);
    }
    // A backup of the store files, taken before the erasure. The ledger is not in it.
    for (var name : List.of("memories.log", "sessions.log")) {
      Files.copy(directory.resolve(name), backup.resolve(name));
    }
    clock.advance(Duration.ofMinutes(5));
    try (var opened = new Opened()) {
      opened.memory.erase(JORDAN_SELF, JORDAN, "DSAR-317");
      opened.memory.erasurePurge().runNow();
    }
    // The backup is restored over the store files.
    for (var name : List.of("memories.log", "sessions.log")) {
      Files.copy(
          backup.resolve(name), directory.resolve(name), StandardCopyOption.REPLACE_EXISTING);
    }
    Files.walk(backup)
        .sorted(java.util.Comparator.reverseOrder())
        .forEach(p -> p.toFile().delete());
    clock.advance(Duration.ofMinutes(5));
    try (var reopened = new Opened()) {
      var memory = reopened.memory;
      assertJordanHidden(memory);
      assertRileyIntact(memory);
      // Erased again, so pending again, with a fresh deadline.
      var status = memory.erasureStatus("DSAR-317").orElseThrow();
      assertThat(status.purgeStatus()).isEqualTo(PurgeStatus.PENDING);
      assertThat(status.purgeDeadline()).isEqualTo(clock.instant().plus(Duration.ofHours(24)));

      memory.erasurePurge().runNow();

      assertThat(erasedOnDisk()).isEmpty();
      assertKeptOnDisk();
    }
  }

  @Test
  void theRestoreGuardKeepsWhatTheSegmentGainedAfterItsErasure() {
    try (var opened = new Opened()) {
      writeBoth(opened.memory);
      clock.advance(Duration.ofMinutes(1));
      opened.memory.erase(JORDAN_SELF, JORDAN, "DSAR-317");
      clock.advance(Duration.ofMinutes(1));
      opened.memory.remember(
          JORDAN_SELF,
          record(opened.memory, JORDAN, "after", "Written after the erasure", "jordan"));
    }
    try (var reopened = new Opened()) {
      assertThat(reopened.memory.engine().records(JORDAN))
          .extracting(MemoryRecord::content)
          .containsExactly("Written after the erasure");
      assertThat(reopened.memory.erasureStatus("DSAR-317").orElseThrow().purgeStatus())
          .isEqualTo(PurgeStatus.PENDING);
    }
  }

  /**
   * The pass does not hold the store's write lock: a memory remembered and a turn appended from
   * another thread while the pass runs complete without waiting for it and survive a restart, and
   * the erased bytes are still gone. The write is made from a purge step, which runs inside the
   * pass after the store rewrites.
   */
  @Test
  void writesDuringThePassCompleteAndSurvive() throws Exception {
    try (var opened = new Opened()) {
      var memory = opened.memory;
      writeBoth(memory);
      memory.erase(JORDAN_SELF, JORDAN, "DSAR-317");
      var writer = java.util.concurrent.Executors.newSingleThreadExecutor();
      try {
        memory
            .erasurePurge()
            .addStep(
                "concurrent writer",
                () -> {
                  var done =
                      writer.submit(
                          () -> {
                            memory.remember(
                                RILEY_SELF,
                                record(memory, RILEY, "mid", "Written during the purge", "Riley"));
                            memory.append(
                                RILEY_SELF,
                                RILEY.withSession("chat-2"),
                                MemoryMessage.user("A turn during the purge", memory.now()));
                          });
                  try {
                    done.get(10, java.util.concurrent.TimeUnit.SECONDS);
                  } catch (Exception e) {
                    throw new AssertionError("a write waited for the purge pass", e);
                  }
                });

        assertThat(memory.purgePending()).hasSize(1);
      } finally {
        writer.shutdownNow();
      }
      assertThat(erasedOnDisk()).isEmpty();
    }
    try (var reopened = new Opened()) {
      assertThat(reopened.memory.engine().records(RILEY))
          .extracting(MemoryRecord::content)
          .containsExactlyInAnyOrder(KEPT_MEMORY, "Written during the purge");
      assertThat(DiskScan.find(directory, "A turn during the purge")).isNotEmpty();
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
