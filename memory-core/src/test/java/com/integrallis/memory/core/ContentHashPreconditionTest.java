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

import com.integrallis.memory.api.admission.AdmissionDecision;
import com.integrallis.memory.api.admission.AdmissionJournal;
import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.StaleWriteException;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.temporal.InvalidationReason;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * #24: a write can name the content hash it expects to replace. A mismatch is a conflict that names
 * the current head and writes nothing; of two writers holding the same hash, exactly one wins.
 */
class ContentHashPreconditionTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant T1 = Instant.parse("2026-04-01T00:00:00Z");

  private MemoryStore store;
  private final List<AdmissionJournal.Entry> lines = new ArrayList<>();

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

  private AdmissionDecision supersede(
      String id, String expectedHash, MemoryRecord replacement, float... v) {
    return store.supersede(
        SCOPE,
        id,
        expectedHash,
        replacement,
        v,
        AdmissionSettings.defaults(),
        d -> {},
        T1,
        "test",
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));
  }

  @Test
  void aMatchingHashSupersedesAndLinksTheReplacement() {
    var original = record("m1", "Jordan prefers email.");
    store.admit(
        original,
        new float[] {1, 0, 0},
        AdmissionSettings.defaults(),
        d -> {},
        T0,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));

    var decision =
        supersede("m1", original.contentHash(), record("m2", "Jordan prefers phone."), 0, 1, 0);

    assertThat(decision).isInstanceOf(AdmissionDecision.Admitted.class);
    var old = store.get(SCOPE, "m1").orElseThrow();
    assertThat(old.validity().isValidAt(T1)).as("the old version is closed").isFalse();
    assertThat(old.validity().isValidAt(T0)).as("history stays answerable").isTrue();
    assertThat(old.metadata()).containsEntry(MemoryStore.SUPERSEDED_BY_KEY, "m2");
    assertThat(store.get(SCOPE, "m2")).isPresent();
  }

  @Test
  void aMismatchedHashIsAConflictThatNamesTheCurrentHashAndWritesNothing() {
    var original = record("m1", "Jordan prefers email.");
    store.admit(
        original,
        new float[] {1, 0, 0},
        AdmissionSettings.defaults(),
        d -> {},
        T0,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));
    lines.clear();

    assertThatThrownBy(
            () -> supersede("m1", "not-the-hash", record("m2", "Jordan prefers phone."), 0, 1, 0))
        .isInstanceOfSatisfying(
            StaleWriteException.class,
            e -> {
              assertThat(e.expectedHash()).isEqualTo("not-the-hash");
              assertThat(e.currentHash()).contains(original.contentHash());
              assertThat(e.currentId()).contains("m1");
            });
    assertThat(store.get(SCOPE, "m1").orElseThrow().validity().isValidAt(T1)).isTrue();
    assertThat(store.get(SCOPE, "m2")).isEmpty();
    assertThat(lines)
        .singleElement()
        .satisfies(
            line -> {
              assertThat(line.outcome()).isEqualTo(AdmissionJournal.Outcome.CONFLICT);
              assertThat(line.recordId()).isEqualTo("m1");
              assertThat(line.detail()).contains("not-the-hash");
            });
  }

  @Test
  void aStaleHashAfterAnotherWriterWonNamesTheWinnersHash() {
    var original = record("m1", "Jordan prefers email.");
    store.admit(
        original,
        new float[] {1, 0, 0},
        AdmissionSettings.defaults(),
        d -> {},
        T0,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));
    var winner = record("m2", "Jordan prefers phone.");
    supersede("m1", original.contentHash(), winner, 0, 1, 0);

    assertThatThrownBy(
            () ->
                supersede(
                    "m1", original.contentHash(), record("m3", "Jordan prefers post."), 0, 0, 1))
        .isInstanceOfSatisfying(
            StaleWriteException.class,
            e -> {
              assertThat(e.currentHash()).contains(winner.contentHash());
              assertThat(e.currentId()).contains("m2");
            });
    assertThat(store.get(SCOPE, "m3")).isEmpty();
  }

  @Test
  void ofTwoConcurrentWritersHoldingTheSameHashExactlyOneWins() throws Exception {
    var original = record("m1", "Jordan prefers email.");
    store.admit(
        original,
        new float[] {1, 0, 0},
        AdmissionSettings.defaults(),
        d -> {},
        T0,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));
    var start = new CountDownLatch(1);
    var conflicts = new AtomicReference<StaleWriteException>();
    var wins = new ArrayList<String>();
    try (var pool = Executors.newFixedThreadPool(2)) {
      for (var content : List.of("Jordan prefers phone.", "Jordan prefers post.")) {
        pool.submit(
            () -> {
              start.await();
              var replacement = record("r-" + content.hashCode(), content);
              try {
                supersede("m1", original.contentHash(), replacement, 0, 1, 0);
                synchronized (wins) {
                  wins.add(replacement.id());
                }
              } catch (StaleWriteException e) {
                conflicts.set(e);
              }
              return null;
            });
      }
      start.countDown();
    }
    assertThat(wins).hasSize(1);
    assertThat(conflicts.get()).isNotNull();
    assertThat(conflicts.get().currentId()).contains(wins.getFirst());
    assertThat(conflicts.get().currentHash())
        .contains(store.get(SCOPE, wins.getFirst()).orElseThrow().contentHash());
  }

  @Test
  void aConditionalInvalidationRefusesAStaleHashAndLeavesTheRecordOpen() {
    var original = record("m1", "Jordan prefers email.");
    store.admit(
        original,
        new float[] {1, 0, 0},
        AdmissionSettings.defaults(),
        d -> {},
        T0,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));

    assertThatThrownBy(
            () ->
                store.invalidate(
                    SCOPE,
                    "m1",
                    "stale",
                    InvalidationReason.RETRACTED,
                    "test",
                    T1,
                    com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                        "test: writes the engine directly")))
        .isInstanceOf(StaleWriteException.class);
    assertThat(store.get(SCOPE, "m1").orElseThrow().validity().isValidAt(T1)).isTrue();

    assertThat(
            store.invalidate(
                SCOPE,
                "m1",
                original.contentHash(),
                InvalidationReason.RETRACTED,
                "test",
                T1,
                com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                    "test: writes the engine directly")))
        .isTrue();
    assertThat(store.get(SCOPE, "m1").orElseThrow().validity().isValidAt(T1)).isFalse();
  }
}
