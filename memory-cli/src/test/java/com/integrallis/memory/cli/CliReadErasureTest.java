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

import com.integrallis.memory.api.admission.AdmissionJournal;
import com.integrallis.memory.api.erasure.PurgeStatus;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.facade.Memory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * #317: a CLI read takes no store lock, so another process may be writing the store. A read must
 * leave every file byte-identical: it never resumes erasures and never runs a purge pass, even with
 * an erasure past its deadline, so it can neither rewrite a log under a live writer (losing what
 * the writer appends) nor try to purge a vector collection it never opened.
 */
class CliReadErasureTest {

  private static final MemoryScope RILEY = MemoryScope.of("acme", "riley");
  private static final Principal RILEY_SELF = Principal.user("riley", "acme");

  @TempDir Path home;

  private Path store() {
    return home.resolve("store");
  }

  private CliRun cli(String... args) {
    var all = new ArrayList<String>(List.of("--store", store().toString()));
    all.addAll(List.of(args));
    return CliRun.in(home, Map.of(), all.toArray(String[]::new));
  }

  /** A facade over the CLI's store, with a 1 ms purge window so every erasure is overdue. */
  private Memory facade(boolean resume) {
    var memory =
        Memory.builder()
            .embedder(new CliRun.BagOfWords())
            .persistentIn(store())
            .purgeWindow(Duration.ofMillis(1))
            .purgeScheduling(false)
            .resumeErasuresOnBuild(resume)
            .build();
    memory.engine().admissionJournal(AdmissionJournal.toFile(store().resolve("journal.ndjson")));
    return memory;
  }

  /** A store with a vector collection (written by the CLI) and an overdue pending erasure. */
  private void storeWithAnOverdueErasure() throws Exception {
    assertThat(cli("remember", "Jordan keeps bees.").exit()).isZero();
    try (var memory = facade(true)) {
      memory.remember(
          RILEY_SELF,
          MemoryRecord.create(
              "r1",
              RILEY,
              MemoryType.SEMANTIC.id(),
              "Kestrel77 riley note",
              Map.of("subject", "Kestrel77subj", "predicate", "note", "authority", "HUMAN"),
              Instant.now()));
      memory.erase(RILEY_SELF, RILEY, "E1");
    }
    Thread.sleep(20);
  }

  private Map<String, byte[]> files() throws Exception {
    var out = new TreeMap<String, byte[]>();
    try (var walk = Files.walk(store())) {
      for (var file : walk.filter(Files::isRegularFile).toList()) {
        out.put(store().relativize(file).toString(), Files.readAllBytes(file));
      }
    }
    return out;
  }

  private static void assertSameFiles(Map<String, byte[]> before, Map<String, byte[]> after) {
    assertThat(after.keySet()).isEqualTo(before.keySet());
    before.forEach(
        (name, bytes) ->
            assertThat(after.get(name)).as("%s byte-identical", name).isEqualTo(bytes));
  }

  @Test
  void readsNeverResumeErasuresOrRunAPassAndLogNoFailure() throws Exception {
    storeWithAnOverdueErasure();
    var before = files();
    var logged = new ArrayList<LogRecord>();
    var handler =
        new Handler() {
          @Override
          public void publish(LogRecord record) {
            if (record.getLevel().intValue() >= Level.WARNING.intValue()) {
              logged.add(record);
            }
          }

          @Override
          public void flush() {}

          @Override
          public void close() {}
        };
    var root = Logger.getLogger("");
    root.addHandler(handler);
    try {
      for (var command : List.of(new String[] {"list"}, new String[] {"list", "--all"})) {
        assertThat(cli(command).exit()).as(String.join(" ", command)).isZero();
      }
    } finally {
      root.removeHandler(handler);
    }

    assertThat(logged).extracting(LogRecord::getMessage).isEmpty();
    assertSameFiles(before, files());
    try (var memory = facade(false)) {
      assertThat(memory.erasureStatus("acme", "E1").orElseThrow().purgeStatus())
          .as("no pass ran on a read")
          .isEqualTo(PurgeStatus.PENDING);
    }
  }

  /**
   * CliResumeJournal (#317): a CLI write that purges an overdue erasure does so with the journal
   * attached, so the pass removes the erased segment's journal lines before it certifies PURGED.
   * Before, the facade resumed and certified before the CLI attached the journal, and the lines
   * stayed in the file for good.
   */
  @Test
  void aWriteThatPurgesAnOverdueErasureRemovesItsJournalLines() throws Exception {
    storeWithAnOverdueErasure();
    var journal = store().resolve("journal.ndjson");
    assertThat(Files.readString(journal)).contains("Kestrel77subj");

    assertThat(cli("remember", "Jordan likes green tea.").exit()).isZero();

    try (var memory = facade(false)) {
      var status = memory.erasureStatus("acme", "E1").orElseThrow();
      assertThat(status.purgeStatus()).isEqualTo(PurgeStatus.PURGED);
      // The line the CLI's attach removed counts toward the erasure.
      assertThat(status.journalEntriesRedacted().orElse(0)).isPositive();
    }
    assertThat(Files.readString(journal)).doesNotContain("Kestrel77subj");
  }

  @Test
  void aReadUnderALiveWriterLosesNothingTheWriterWrites() throws Exception {
    storeWithAnOverdueErasure();
    try (var writer = facade(false)) {
      var before = files();

      assertThat(cli("list").exit()).isZero();

      assertSameFiles(before, files());
      writer.remember(
          RILEY_SELF,
          MemoryRecord.create(
              "after",
              RILEY,
              MemoryType.SEMANTIC.id(),
              "written by the live writer after the read",
              Map.of("authority", "HUMAN"),
              Instant.now()));
    }
    try (var reopened = facade(false)) {
      assertThat(reopened.engine().get(RILEY, "after")).isPresent();
    }
  }
}
