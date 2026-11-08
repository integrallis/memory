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
import com.integrallis.memory.api.admission.AdmissionJournal.Outcome;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.model.WorkingMemory;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.core.codec.WorkingMemoryCodec;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.FileDocumentStore;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * #294 follow-up: a session an earlier build wrote with a document-store TTL is re-saved without
 * one the first time the store is opened by this build, so it falls under {@link
 * WorkingMemorySessions}' own expiry and its staged memories are reported when it expires, instead
 * of the store hiding it unreported.
 *
 * <p>The seeded entries are written as that build wrote them: the key {@code "wm" + US + segmentKey
 * + US + sessionId} and {@code documents.put(key, WorkingMemoryCodec.encode(memory), memory.ttl())}
 * ({@code WorkingMemorySessions.java:157} at commit 10990eb, the last before #294).
 */
class SessionStoreTtlMigrationTest {

  private static final char US = (char) 0x1F;
  private static final MemoryScope SEGMENT = MemoryScope.of("acme", "jordan");
  private static final MemoryScope SESSION = SEGMENT.withSession("s-1");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Duration TTL = Duration.ofMillis(500);

  @TempDir Path directory;

  private final AtomicReference<Instant> clock = new AtomicReference<>(T0);
  private final List<AdmissionJournal.Entry> lines =
      Collections.synchronizedList(new ArrayList<>());
  private MemoryStore longTerm;

  @BeforeEach
  void setUp() {
    longTerm =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(3),
            null,
            RetrievalSettings.defaults().semanticOnly());
    longTerm.admissionJournal(AdmissionJournal.inMemory(lines));
  }

  @AfterEach
  void tearDown() {
    longTerm.close();
  }

  private Path log() {
    return directory.resolve("sessions.log");
  }

  private FileDocumentStore open() {
    return new FileDocumentStore(log(), clock::get);
  }

  private static String keyOf(MemoryScope scope) {
    return "wm" + US + scope.segmentKey() + US + scope.sessionId().orElseThrow();
  }

  private static WorkingMemory sessionWithTwoStaged(MemoryScope scope) {
    return new WorkingMemory(
        scope,
        List.of(),
        Optional.empty(),
        List.of(
            MemoryRecord.create(
                "x-a", scope, MemoryType.SEMANTIC, "Jordan is moving to Lisbon.", Map.of(), T0),
            MemoryRecord.create(
                "x-b", scope, MemoryType.SEMANTIC, "Jordan's build uses Gradle.", Map.of(), T0)),
        Map.of(),
        WorkingMemory.DEFAULT_MAX_TOKENS,
        TTL,
        T0,
        T0);
  }

  /** Writes the session exactly as the build before #294 did: under a store TTL. */
  private void seedAsTheOlderBuildWroteIt(WorkingMemory memory) {
    try (var store = open()) {
      store.put(keyOf(memory.scope()), WorkingMemoryCodec.encode(memory), memory.ttl());
    }
  }

  private List<AdmissionJournal.Entry> retired() {
    return lines.stream().filter(l -> l.outcome() == Outcome.RETIRED).toList();
  }

  @Test
  void aSessionAnOlderBuildWroteWithAStoreTtlIsReportedWhenItExpires() {
    seedAsTheOlderBuildWroteIt(sessionWithTwoStaged(SESSION));

    try (var store = open()) {
      var sessions = new WorkingMemorySessions(store, longTerm);
      var later = T0.plusSeconds(1);
      clock.set(later);

      // The store no longer hides it at its old TTL: the sweep finds it and reports what it held.
      var sweep = sessions.expireIdle(later);

      assertThat(sweep.sessions()).isEqualTo(1);
      assertThat(sweep.staged()).isEqualTo(2);
      assertThat(retired())
          .extracting(AdmissionJournal.Entry::recordId)
          .containsExactly("x-a", "x-b");
      assertThat(sessions.discards().stagedExpired()).isEqualTo(2);
    }
  }

  @Test
  void theMigrationSurvivesARestartAndCountsWhatItResaved() {
    seedAsTheOlderBuildWroteIt(sessionWithTwoStaged(SESSION));
    seedAsTheOlderBuildWroteIt(sessionWithTwoStaged(SEGMENT.withSession("s-2")));

    try (var store = open()) {
      assertThat(new WorkingMemorySessions(store, longTerm).storeTtlSessionsResaved()).isEqualTo(2);
    }
    clock.set(T0.plusSeconds(1));
    try (var store = open()) {
      // Replayed from the log after the old TTL: still there, so it can still be reported.
      assertThat(store.get(keyOf(SESSION))).isPresent();
      var sessions = new WorkingMemorySessions(store, longTerm);
      assertThat(sessions.get(SESSION, T0.plusSeconds(1))).isEmpty();
      assertThat(sessions.discards().stagedExpired()).isEqualTo(2);
    }
  }

  @Test
  void itRunsOnceAndAppendsNothingOnLaterOpens() throws Exception {
    seedAsTheOlderBuildWroteIt(sessionWithTwoStaged(SESSION));
    try (var store = open()) {
      assertThat(new WorkingMemorySessions(store, longTerm).storeTtlSessionsResaved()).isEqualTo(1);
    }
    var size = Files.size(log());

    try (var store = open()) {
      assertThat(new WorkingMemorySessions(store, longTerm).storeTtlSessionsResaved()).isZero();
    }
    try (var store = open()) {
      new WorkingMemorySessions(store, longTerm);
    }

    assertThat(Files.size(log())).isEqualTo(size);
  }

  @Test
  void theResavedSessionIsTheSameSession() {
    var original = sessionWithTwoStaged(SESSION);
    seedAsTheOlderBuildWroteIt(original);

    try (var store = open()) {
      var sessions = new WorkingMemorySessions(store, longTerm);
      assertThat(sessions.get(SESSION, T0)).contains(original);
      assertThat(sessions.listSessions(SEGMENT)).containsExactly("s-1");
    }
  }

  @Test
  void aSessionWhoseStoreTtlHadAlreadyLapsedCannotBeRecoveredThroughTheStore() {
    // What the store allows: get and keysWithPrefix hide an entry once its TTL lapses, so a session
    // that expired under the older build before this one opened the store is not visible to the
    // migration, and stays unreported, as it was.
    seedAsTheOlderBuildWroteIt(sessionWithTwoStaged(SESSION));
    clock.set(T0.plusSeconds(1));

    try (var store = open()) {
      var sessions = new WorkingMemorySessions(store, longTerm);
      assertThat(sessions.storeTtlSessionsResaved()).isZero();
      assertThat(sessions.expireIdle(T0.plusSeconds(1)).sessions()).isZero();
      assertThat(retired()).isEmpty();
    }
  }
}
