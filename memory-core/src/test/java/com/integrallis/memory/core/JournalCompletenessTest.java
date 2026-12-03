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
package com.integrallis.memory.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.admission.AdmissionJournal;
import com.integrallis.memory.api.admission.AdmissionJournal.Outcome;
import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.provenance.Trust;
import com.integrallis.memory.api.provenance.Verification;
import com.integrallis.memory.api.temporal.InvalidationReason;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * #50: every operation that changes a record writes a journal line; a record's history is
 * reconstructible from the journal alone; the sequence is per scope, contiguous under concurrency
 * and monotonic across a restart; the line format is pinned at v1.
 */
class JournalCompletenessTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant T1 = Instant.parse("2026-04-01T00:00:00Z");

  private MemoryStore store;
  private final List<AdmissionJournal.Entry> lines =
      Collections.synchronizedList(new ArrayList<>());

  @BeforeEach
  void setUp() {
    store =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(3),
            null,
            com.integrallis.memory.api.query.RetrievalSettings.defaults().semanticOnly());
    store.admissionJournal(AdmissionJournal.inMemory(lines));
  }

  @AfterEach
  void tearDown() {
    store.close();
  }

  private static MemoryRecord record(String id, String content) {
    return MemoryRecord.create(
        id, SCOPE, MemoryType.SEMANTIC, content, Map.of("authority", "AGENT"), T0);
  }

  private List<Outcome> outcomesFor(String id) {
    return lines.stream()
        .filter(l -> l.recordId().equals(id))
        .map(AdmissionJournal.Entry::outcome)
        .toList();
  }

  @Test
  void aDirectWriteIsJournalled() {
    store.remember(record("d", "Written directly."), new float[] {1, 0, 0});
    assertThat(outcomesFor("d")).containsExactly(Outcome.ADMITTED);
    assertThat(lines.getFirst().detail()).contains("direct");
  }

  @Test
  void aRetractionIsJournalled() {
    // The single-record hard delete is gone (#470); a record is removed from use by a journalled
    // retraction, and its bytes only by segment erasure.
    store.remember(record("f", "To be retracted."), new float[] {1, 0, 0});
    store.invalidate(
        SCOPE,
        "f",
        com.integrallis.memory.api.temporal.InvalidationClaim.of(
            T1, InvalidationReason.RETRACTED, "riley", T1));
    assertThat(outcomesFor("f")).containsExactly(Outcome.ADMITTED, Outcome.RETIRED);
  }

  @Test
  void aSegmentErasureIsJournalled() {
    store.remember(record("e", "To be erased."), new float[] {1, 0, 0});
    store.erase(SCOPE, "req-1", T1, "dpo", true);
    assertThat(lines)
        .filteredOn(line -> line.outcome() == Outcome.EXCISED)
        .extracting(AdmissionJournal.Entry::recordId)
        .contains("req-1");
  }

  @Test
  void aSupersedeJournalsTheClosedVersionAsWellAsTheReplacement() {
    var original = record("m1", "Jordan prefers email.");
    store.admit(
        original,
        new float[] {1, 0, 0},
        AdmissionSettings.defaults(),
        d -> {},
        T0,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));
    store.supersede(
        SCOPE,
        "m1",
        original.contentHash(),
        record("m2", "Jordan prefers phone."),
        new float[] {0, 1, 0},
        AdmissionSettings.defaults(),
        d -> {},
        T1,
        "riley",
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));

    assertThat(outcomesFor("m1")).containsExactly(Outcome.ADMITTED, Outcome.RETIRED);
    assertThat(
            lines.stream()
                .filter(l -> l.recordId().equals("m1") && l.outcome() == Outcome.RETIRED)
                .findFirst()
                .orElseThrow()
                .otherId())
        .contains("m2");
    assertThat(outcomesFor("m2")).containsExactly(Outcome.ADMITTED);
  }

  @Test
  void aRecordsHistoryIsReconstructibleFromTheJournalAlone() {
    var original = record("m1", "Jordan prefers email.");
    store.admit(
        original,
        new float[] {1, 0, 0},
        AdmissionSettings.defaults(),
        d -> {},
        T0,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));
    store.verify(SCOPE, "m1", Verification.by("riley", T0.plusSeconds(60), Trust.CORROBORATED));
    // A verification is metadata, so the version a writer must name is the verified one.
    var verified = store.get(SCOPE, "m1").orElseThrow().contentHash();
    store.supersede(
        SCOPE,
        "m1",
        verified,
        record("m2", "Jordan prefers phone."),
        new float[] {0, 1, 0},
        AdmissionSettings.defaults(),
        d -> {},
        T1,
        "riley",
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));
    store.invalidate(
        SCOPE,
        "m2",
        com.integrallis.memory.api.temporal.InvalidationClaim.of(
            T1.plusSeconds(60), InvalidationReason.RETRACTED, "riley", T1.plusSeconds(60)));

    var history = AdmissionJournal.history(lines, SCOPE.segmentKey(), "m1");

    assertThat(history)
        .extracting(AdmissionJournal.Entry::outcome)
        .containsExactly(
            Outcome.ADMITTED, Outcome.VERIFIED, Outcome.RETIRED, Outcome.ADMITTED, Outcome.RETIRED);
    assertThat(history).extracting(AdmissionJournal.Entry::sequence).isSorted();
  }

  @Test
  void theSequenceIsContiguousUnderConcurrentWriters() throws Exception {
    try (var pool = Executors.newFixedThreadPool(8)) {
      for (var t = 0; t < 8; t++) {
        var thread = t;
        pool.submit(
            () -> {
              for (var i = 0; i < 25; i++) {
                store.admit(
                    record("c" + thread + "-" + i, "Note " + thread + "-" + i),
                    new float[] {1, thread, i},
                    AdmissionSettings.defaults(),
                    d -> {},
                    T0,
                    com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                        "test: writes the engine directly"));
              }
            });
      }
    }
    var sequences = lines.stream().map(AdmissionJournal.Entry::sequence).sorted().toList();
    assertThat(sequences).hasSize(200);
    for (var i = 0; i < sequences.size(); i++) {
      assertThat(sequences.get(i)).isEqualTo((long) i);
    }
  }

  @Test
  void theSequenceStaysMonotonicAcrossARestartOverAFileJournal(@TempDir Path dir) {
    var file = dir.resolve("journal.ndjson");
    try (var first =
            new MemoryStore(
                new InMemoryDocumentStore(),
                new BruteForceVectorIndex(3),
                null,
                com.integrallis.memory.api.query.RetrievalSettings.defaults().semanticOnly());
        var journal = AdmissionJournal.toFile(file)) {
      first.admissionJournal(journal);
      first.remember(record("a", "One."), new float[] {1, 0, 0});
      first.remember(record("b", "Two."), new float[] {0, 1, 0});
    }
    try (var second =
            new MemoryStore(
                new InMemoryDocumentStore(),
                new BruteForceVectorIndex(3),
                null,
                com.integrallis.memory.api.query.RetrievalSettings.defaults().semanticOnly());
        var journal = AdmissionJournal.toFile(file)) {
      second.admissionJournal(journal);
      second.remember(record("c", "Three."), new float[] {0, 0, 1});
      var all = journal.read().orElseThrow();
      assertThat(all).extracting(AdmissionJournal.Entry::sequence).containsExactly(0L, 1L, 2L);
    }
  }

  private static MemoryStore fresh() {
    return new MemoryStore(
        new InMemoryDocumentStore(),
        new BruteForceVectorIndex(3),
        null,
        com.integrallis.memory.api.query.RetrievalSettings.defaults().semanticOnly());
  }

  @Test
  void aTornFinalJournalLineCostsOnlyThatLineAcrossARestart(@TempDir Path dir) throws Exception {
    var file = dir.resolve("journal.ndjson");
    try (var first = fresh();
        var journal = AdmissionJournal.toFile(file)) {
      first.admissionJournal(journal);
      first.remember(record("a", "One."), new float[] {1, 0, 0});
      first.remember(record("b", "Two."), new float[] {0, 1, 0});
    }
    java.nio.file.Files.writeString(
        file, "{\"v\":1,\"seq\":", java.nio.file.StandardOpenOption.APPEND);

    try (var second = fresh();
        var journal = AdmissionJournal.toFile(file)) {
      assertThat(journal.read().orElseThrow())
          .extracting(AdmissionJournal.Entry::recordId)
          .containsExactly("a", "b");
      second.admissionJournal(journal);
      second.remember(record("c", "Three."), new float[] {0, 0, 1});
    }
    try (var journal = AdmissionJournal.toFile(file)) {
      assertThat(journal.read().orElseThrow())
          .extracting(AdmissionJournal.Entry::sequence)
          .containsExactly(0L, 1L, 2L);
    }
  }

  /**
   * A crash can stop a journal line at any byte, including just before its newline. Whatever the
   * offset, the lines before it stand, the sequence continues after them, and lines written after
   * the reopen are readable on the next one.
   */
  @Test
  void aJournalCutAtEveryByteOfItsLastLineKeepsLaterLines(@TempDir Path dir) throws Exception {
    var file = dir.resolve("journal.ndjson");
    try (var first = fresh();
        var journal = AdmissionJournal.toFile(file)) {
      first.admissionJournal(journal);
      first.remember(record("a", "One."), new float[] {1, 0, 0});
      first.remember(record("b", "Two \u2014 caf\u00e9."), new float[] {0, 1, 0});
    }
    var intact = java.nio.file.Files.readAllBytes(file);
    try (var first = fresh();
        var journal = AdmissionJournal.toFile(file)) {
      first.admissionJournal(journal);
      first.remember(record("c", "Three \u2014 na\u00efve."), new float[] {0, 0, 1});
    }
    var full = java.nio.file.Files.readAllBytes(file);
    for (var cut = intact.length; cut < full.length; cut++) {
      java.nio.file.Files.write(file, java.util.Arrays.copyOf(full, cut));
      try (var second = fresh();
          var journal = AdmissionJournal.toFile(file)) {
        // The tear is reported, byte for byte; opening cuts nothing (#317), the first write does.
        assertThat(journal.tornBytesDropped()).as("cut at %d", cut).isEqualTo(cut - intact.length);
        assertThat(java.nio.file.Files.size(file)).as("cut at %d", cut).isEqualTo(cut);
        assertThat(journal.read().orElseThrow())
            .as("cut at %d", cut)
            .extracting(AdmissionJournal.Entry::recordId)
            .containsExactly("a", "b");
        second.admissionJournal(journal);
        second.remember(record("d", "Four."), new float[] {1, 1, 0});
      }
      try (var journal = AdmissionJournal.toFile(file)) {
        assertThat(journal.tornBytesDropped()).as("cut at %d", cut).isZero();
        var entries = journal.read().orElseThrow();
        assertThat(entries)
            .as("cut at %d", cut)
            .extracting(AdmissionJournal.Entry::recordId)
            .containsExactly("a", "b", "d");
        assertThat(entries)
            .as("cut at %d", cut)
            .extracting(AdmissionJournal.Entry::sequence)
            .containsExactly(0L, 1L, 2L);
      }
    }
  }

  @Test
  void theLineFormatIsPinnedAtV1AndAV1ReaderRefusesOtherVersions() {
    store.remember(record("v", "Versioned."), new float[] {1, 0, 0});
    var entry = lines.getFirst();
    var line = entry.toJsonLine();

    assertThat(line).startsWith("{\"v\":1,");
    assertThat(AdmissionJournal.Entry.parse(line)).isEqualTo(entry);
    assertThatThrownBy(() -> AdmissionJournal.Entry.parse(line.replace("{\"v\":1,", "{\"v\":2,")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("version 2");
  }
}
