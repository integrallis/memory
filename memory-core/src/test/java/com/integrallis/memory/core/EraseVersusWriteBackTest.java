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

import com.integrallis.memory.api.admission.AdmissionJournal;
import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.MemoryGovernor;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.api.store.DocumentStore;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.FileDocumentStore;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * #338: an erasure racing a write on the same segment. Recall's access-time touch rewrote the
 * records it had ranked without the write lock and without checking they were still stored, so a
 * recall overlapping {@link MemoryStore#erase} wrote erased records back after the certificate:
 * readable again, recallable again, and back in the log. A direct {@link MemoryStore#remember}
 * wrote unlocked too, so its document, vector and lexical entries could straddle an erasure.
 *
 * <p>Each trial is a fresh store, one thread looping the write and another erasing the segment once
 * the writer is under way. A trial fails when anything of the erased segment that the erasure
 * should have removed is still there afterwards. The trial counts are what made the defect fail
 * reliably on the unfixed code; the failure rates measured there are in the PR for #338.
 */
class EraseVersusWriteBackTest {

  private static final MemoryScope ERASED = MemoryScope.of("acme", "jordan");
  private static final MemoryScope KEPT = MemoryScope.of("acme", "riley");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final int DIMENSION = 8;
  private static final int RECORDS = 32;

  @TempDir Path directory;

  /** Every record close to the query, so a recall returns (and touches) all of them. */
  private static float[] vectorFor(String text) {
    var vector = new float[DIMENSION];
    vector[0] = 4;
    vector[1 + Math.floorMod(text.hashCode(), DIMENSION - 1)] = 1;
    return vector;
  }

  private static MemoryRecord record(MemoryScope scope, String id) {
    return MemoryRecord.create(
        id,
        scope,
        MemoryType.SEMANTIC,
        "zebra fact " + id + " about " + scope.scopeId(),
        Map.of("subject", scope.scopeId() + "-" + id, "predicate", "note"),
        T0);
  }

  private record Rig(
      MemoryStore store, DocumentStore documents, BruteForceVectorIndex vectors, Bm25TextIndex text)
      implements AutoCloseable {
    @Override
    public void close() {
      store.close();
    }
  }

  private static Rig rig(DocumentStore documents) {
    var vectors = new BruteForceVectorIndex(DIMENSION);
    var text = new Bm25TextIndex();
    var store = new MemoryStore(documents, vectors, text, RetrievalSettings.defaults());
    return new Rig(store, documents, vectors, text);
  }

  private static void seed(MemoryStore store) {
    for (var i = 0; i < RECORDS; i++) {
      for (var scope : List.of(ERASED, KEPT)) {
        var record = record(scope, scope.scopeId() + "-m-" + i);
        store.remember(record, vectorFor(record.content()));
      }
    }
  }

  private static List<MemoryRecord> recallErased(MemoryStore store, boolean touch) {
    return store.recall(
        ERASED,
        "zebra fact",
        vectorFor("zebra fact"),
        RECORDS,
        MemoryFilter.any(),
        T0.plusSeconds(60),
        touch);
  }

  /**
   * Runs {@code writer} in a loop on one thread while this thread erases {@link #ERASED} once the
   * writer has completed {@code warmUp} iterations, then stops the writer and waits for it.
   */
  private static void race(MemoryStore store, int warmUp, Runnable writer) throws Exception {
    var stop = new AtomicBoolean();
    var iterations = new AtomicInteger();
    var started = new CountDownLatch(warmUp);
    var failure = new AtomicReference<Throwable>();
    var thread =
        Thread.ofPlatform()
            .start(
                () -> {
                  try {
                    while (!stop.get()) {
                      writer.run();
                      iterations.incrementAndGet();
                      started.countDown();
                    }
                  } catch (Throwable t) {
                    failure.set(t);
                    while (started.getCount() > 0) {
                      started.countDown();
                    }
                  }
                });
    started.await();
    store.erase(ERASED, "request-338", T0.plusSeconds(120), "test", true);
    // Let the writer finish whatever it had in flight when the erasure returned.
    var after = iterations.get();
    while (iterations.get() < after + 2 && failure.get() == null && thread.isAlive()) {
      Thread.onSpinWait();
    }
    stop.set(true);
    thread.join();
    if (failure.get() != null) {
      throw new AssertionError("writer thread failed", failure.get());
    }
  }

  /** What of the erased segment survived the race, or empty when nothing did. */
  private static List<String> recallLeftovers(Rig rig) {
    var leftovers = new ArrayList<String>();
    var stored = rig.store().records(ERASED);
    if (!stored.isEmpty()) {
      leftovers.add(stored.size() + " records readable");
    }
    var recalled = recallErased(rig.store(), false);
    if (!recalled.isEmpty()) {
      leftovers.add(recalled.size() + " records recallable");
    }
    var vectors = 0;
    var lexical = 0;
    for (var i = 0; i < RECORDS; i++) {
      var id = ERASED.scopeId() + "-m-" + i;
      vectors += rig.vectors().contains(ERASED, id) ? 1 : 0;
      lexical += rig.text().contains(ERASED, id) ? 1 : 0;
    }
    if (vectors > 0) {
      leftovers.add(vectors + " vectors indexed");
    }
    if (lexical > 0) {
      leftovers.add(lexical + " lexical entries indexed");
    }
    return leftovers;
  }

  @Test
  void aRecallTouchingRecordsNeverWritesBackWhatAnOverlappingErasureRemoved() throws Exception {
    var trials = 3000;
    var failed = new ArrayList<String>();
    for (var trial = 0; trial < trials; trial++) {
      try (var rig = rig(new InMemoryDocumentStore())) {
        seed(rig.store());
        race(rig.store(), 1, () -> recallErased(rig.store(), true));
        var leftovers = recallLeftovers(rig);
        if (!leftovers.isEmpty()) {
          failed.add("trial " + trial + ": " + String.join(", ", leftovers));
        }
        // The other segment is untouched by the erasure and still fully recallable.
        assertThat(rig.store().records(KEPT)).hasSize(RECORDS);
      }
    }
    assertThat(failed).as("trials of %d that resurrected erased records", trials).isEmpty();
  }

  @Test
  void aTouchRacingAnErasureLeavesNothingInTheLogAfterAReopen() throws Exception {
    // The durable form of the same defect: the erasure appends its deletions to the log, and a
    // touch that lands after them appends the records again, so a reopen replays them as live.
    // (Erasure on main does not compact the log, so the raw bytes of the erased puts that
    // preceded the deletions stay in it until #317's compaction lands; a raw-byte scan here would
    // fail with or without this race, and would measure #317, not #338.)
    var trials = 100;
    var failed = new ArrayList<String>();
    for (var trial = 0; trial < trials; trial++) {
      var log = directory.resolve("memories-" + trial + ".log");
      try (var rig = rig(new FileDocumentStore(log))) {
        seed(rig.store());
        race(rig.store(), 1, () -> recallErased(rig.store(), true));
      }
      try (var reopened = rig(new FileDocumentStore(log))) {
        var stored = reopened.store().records(ERASED);
        if (!stored.isEmpty()) {
          failed.add("trial " + trial + ": " + stored.size() + " records replayed from the log");
        }
        assertThat(reopened.store().records(KEPT)).hasSize(RECORDS);
      }
    }
    assertThat(failed).as("trials of %d whose log replays erased records", trials).isEmpty();
  }

  /**
   * #312 left a direct {@code remember} concurrent with an erasure uncovered. The decision: a write
   * that lands after the erasure is a new write and stands, as it would if it arrived a second
   * later; one that lands before is erased. What may not happen is a write split across the erasure
   * — its document gone and its vector or lexical entry left, or its journal line written after the
   * redaction for a record the erasure removed.
   */
  @Test
  void aRememberRacingAnErasureLandsWhollyBeforeOrWhollyAfterIt() throws Exception {
    var trials = 300;
    var failed = new ArrayList<String>();
    for (var trial = 0; trial < trials; trial++) {
      var sink = Collections.synchronizedList(new ArrayList<AdmissionJournal.Entry>());
      try (var rig = rig(new InMemoryDocumentStore())) {
        rig.store().admissionJournal(AdmissionJournal.inMemory(sink));
        var next = new AtomicInteger();
        Supplier<MemoryRecord> fresh = () -> record(ERASED, "r-" + next.getAndIncrement());
        race(
            rig.store(),
            1,
            () -> {
              var direct = fresh.get();
              rig.store().remember(direct, vectorFor(direct.content()));
              var admitted = fresh.get();
              rig.store()
                  .admit(
                      admitted,
                      vectorFor(admitted.content()),
                      AdmissionSettings.defaults(),
                      MemoryGovernor.none(),
                      T0,
                      com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                          "test: writes the engine directly"));
            });
        var problems = splitWrites(rig, next.get(), sink);
        if (!problems.isEmpty()) {
          failed.add("trial " + trial + ": " + String.join(", ", problems));
        }
      }
    }
    assertThat(failed).as("trials of %d with a write split across the erasure", trials).isEmpty();
  }

  private static List<String> splitWrites(Rig rig, int written, List<AdmissionJournal.Entry> sink) {
    var problems = new ArrayList<String>();
    var stored = new java.util.HashSet<String>();
    rig.store().records(ERASED).forEach(record -> stored.add(record.id()));
    for (var i = 0; i < written; i++) {
      var id = "r-" + i;
      var document = stored.contains(id);
      var vector = rig.vectors().contains(ERASED, id);
      var lexical = rig.text().contains(ERASED, id);
      if (document != vector || document != lexical) {
        problems.add(id + " document=" + document + " vector=" + vector + " lexical=" + lexical);
      }
    }
    // What a reader of the journal sees (#317): an erased segment's lines are hidden by epoch at
    // once and removed by the purge pass, so a split write is one whose line a reader still sees.
    List<AdmissionJournal.Entry> lines = rig.store().journalEntries(ERASED).orElseThrow();
    for (var line : lines) {
      if (line.scope().equals(ERASED.segmentKey())
          && line.outcome() != AdmissionJournal.Outcome.EXCISED
          && !stored.contains(line.recordId())) {
        problems.add("journal names erased " + line.recordId() + " (" + line.outcome() + ")");
      }
    }
    // And what is physically left once the purge pass has run: the sink itself, not the hiding
    // read, so a line still in the journal is seen whether or not a read would show it.
    for (var erasure : rig.store().erasureLedger().entries()) {
      rig.store().reRedactJournal(erasure);
    }
    rig.store().purgeErasedBytes();
    synchronized (sink) {
      for (var line : sink) {
        if (line.scope().equals(ERASED.segmentKey())
            && line.outcome() != AdmissionJournal.Outcome.EXCISED
            && !stored.contains(line.recordId())) {
          problems.add(
              "journal still holds erased " + line.recordId() + " (" + line.outcome() + ")");
        }
      }
    }
    return problems;
  }
}
