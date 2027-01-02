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
package com.integrallis.memory.spring.ai.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.erasure.PurgeStatus;
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.store.DocumentStore;
import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.store.embedded.FileDocumentStore;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.session.CreateSessionRequest;
import org.springframework.ai.session.DefaultSessionService;
import org.springframework.ai.session.SessionAttributes;
import org.springframework.ai.session.SessionService;
import org.springframework.ai.session.compaction.CompactionStrategy;
import org.springframework.ai.session.compaction.TurnCountTrigger;
import org.springframework.ai.session.compaction.WindowCompactionStrategy;

/**
 * Second review of #445 (probes P8, P9b, P9c): an erasure that lands while a compaction decides
 * does not let the forward write the erased turns back, and an erasure is never certified PURGED
 * while the Spring AI session log still holds the words, whether its session step failed, its
 * compaction failed, or it was resumed after a restart.
 */
class SessionErasureCertificationTest {

  private static final Principal JORDAN = Principal.user("jordan", "acme");
  private static final MemoryScope SEGMENT = MemoryScope.of("acme", "jordan");
  private static final String SSN = "123-45-6789";

  /** A real store whose deletes or compactions can be made to fail, as a full disk would. */
  static final class FaultyStore implements DocumentStore {
    final DocumentStore delegate;
    final AtomicInteger failCompactions = new AtomicInteger();
    final AtomicInteger failDeletes = new AtomicInteger();
    final AtomicInteger compactions = new AtomicInteger();

    FaultyStore(DocumentStore delegate) {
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
    public Optional<String> get(String key) {
      return delegate.get(key);
    }

    @Override
    public boolean contains(String key) {
      return delegate.contains(key);
    }

    @Override
    public boolean delete(String key) {
      if (failDeletes.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
        throw new java.io.UncheckedIOException(new java.io.IOException("disk full"));
      }
      return delegate.delete(key);
    }

    @Override
    public List<String> keysWithPrefix(String prefix) {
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
      if (failCompactions.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
        throw new java.io.UncheckedIOException(new java.io.IOException("disk full"));
      }
      compactions.incrementAndGet();
      delegate.compact();
    }

    @Override
    public void close() {
      delegate.close();
    }
  }

  private static Memory.Builder memoryWith(MemorySessionRepository repository) {
    var builder = Memory.builder().embedder(SessionFixtures.wordEmbedder()).purgeScheduling(false);
    SessionErasure.register(builder, repository, "anonymous");
    return builder;
  }

  private static SessionService jordansSession(MemorySessionRepository repository, String id) {
    SessionService service = DefaultSessionService.builder().sessionRepository(repository).build();
    service.create(
        CreateSessionRequest.builder()
            .id(id)
            .metadata(SessionAttributes.PRINCIPAL_NAME, "jordan")
            .build());
    service.appendMessage(id, new UserMessage("My SSN is " + SSN + "."));
    return service;
  }

  private static PurgeStatus status(Memory memory, String requestId) {
    return memory.erasureStatus("acme", requestId).orElseThrow().purgeStatus();
  }

  @Test
  void p8AnErasureWhileTheStrategyDecidesDoesNotLetTheForwardWriteTheTurnsBack() {
    var repository =
        MemorySessionRepository.builder()
            .documents(new InMemoryDocumentStore())
            .tenant("acme")
            .build();
    try (var memory = memoryWith(repository).build()) {
      var service = jordansSession(repository, "chat-1");
      for (var said : List.of("Plan the weekend.", "Rainy.", "Sunday.")) {
        service.appendMessage("chat-1", new UserMessage(said));
      }
      var window = WindowCompactionStrategy.builder().lastTurns(1).build();
      CompactionStrategy slow =
          request -> {
            var result = window.compact(request);
            // A summarizing strategy takes seconds; the erasure lands meanwhile.
            memory.erase(JORDAN, SEGMENT, "req-mid");
            return result;
          };
      var forwarding =
          ForwardingCompactionStrategy.builder()
              .delegate(slow)
              .memory(memory)
              .repository(repository)
              .defaultSubject("anonymous")
              .build();

      assertThatThrownBy(() -> service.compact("chat-1", new TurnCountTrigger(2), forwarding))
          .hasMessageContaining("Session not found");

      assertThat(
              memory
                  .session(SEGMENT.withSession("chat-1"))
                  .map(m -> m.messages())
                  .orElse(List.of())
                  .stream()
                  .map(MemoryMessage::content))
          .noneMatch(c -> c.contains(SSN));
    }
  }

  @Test
  void p9bAnErasureStepThatThrowsLeavesTheErasureBegunUntilAPassReRunsIt() {
    var calls = new AtomicInteger();
    var builder = Memory.builder().embedder(SessionFixtures.wordEmbedder()).purgeScheduling(false);
    builder.erasureStep(
        certificate -> {
          if (calls.incrementAndGet() == 1) {
            throw new IllegalStateException("step fails once");
          }
          return 0;
        });
    try (var memory = builder.build()) {
      assertThatThrownBy(() -> memory.erase(JORDAN, SEGMENT, "req-b"))
          .hasMessageContaining("step fails once");
      assertThat(status(memory, "req-b")).isEqualTo(PurgeStatus.BEGUN);

      memory.purgePending();

      assertThat(calls.get()).isGreaterThanOrEqualTo(2);
      assertThat(status(memory, "req-b")).isEqualTo(PurgeStatus.PURGED);
    }
  }

  @Test
  void aStepThatKeepsFailingNeverLetsTheErasureBeCertified() {
    var builder = Memory.builder().embedder(SessionFixtures.wordEmbedder()).purgeScheduling(false);
    builder.erasureStep(
        certificate -> {
          throw new IllegalStateException("step always fails");
        });
    try (var memory = builder.build()) {
      assertThatThrownBy(() -> memory.erase(JORDAN, SEGMENT, "req-c"));
      try {
        memory.purgePending();
      } catch (RuntimeException expected) {
        // the pass may report the stuck erasure; either way it is not certified
      }
      assertThat(status(memory, "req-c")).isNotEqualTo(PurgeStatus.PURGED);
    }
  }

  @Test
  void p9cAFailingSessionCompactionIsNeverCertifiedPurgedWithTheWordsOnDisk(@TempDir Path dir)
      throws Exception {
    var log = dir.resolve("sessions.log");
    var store = new FaultyStore(new FileDocumentStore(log));
    var repository = MemorySessionRepository.builder().documents(store).tenant("acme").build();
    try (var memory = memoryWith(repository).build()) {
      jordansSession(repository, "chat-1");
      // The compaction fails in the erasure and again in the first pass.
      store.failCompactions.set(2);

      assertThatThrownBy(() -> memory.erase(JORDAN, SEGMENT, "req-9c"));
      try {
        memory.purgePending();
      } catch (RuntimeException expected) {
        // the pass reports the session store it could not rewrite
      }
      assertThat(status(memory, "req-9c")).isNotEqualTo(PurgeStatus.PURGED);
      assertThat(Files.readString(log)).contains(SSN);

      memory.purgePending();

      assertThat(status(memory, "req-9c")).isEqualTo(PurgeStatus.PURGED);
      assertThat(Files.readString(log)).doesNotContain(SSN);
    } finally {
      store.close();
    }
  }

  @Test
  void anErasureResumedOnBuildReachesTheSessionLog(@TempDir Path dir) throws Exception {
    var memoryDir = dir.resolve("memory");
    var log = dir.resolve("sessions.log");
    // First run: the session store cannot delete, so the erasure stays BEGUN with the session
    // still readable.
    var first = new FaultyStore(new FileDocumentStore(log));
    var repository = MemorySessionRepository.builder().documents(first).tenant("acme").build();
    try (var memory = memoryWith(repository).persistentIn(memoryDir).build()) {
      jordansSession(repository, "chat-1");
      first.failDeletes.set(Integer.MAX_VALUE);
      assertThatThrownBy(() -> memory.erase(JORDAN, SEGMENT, "req-r"));
      assertThat(status(memory, "req-r")).isEqualTo(PurgeStatus.BEGUN);
    } finally {
      first.close();
    }

    // Restart: the guard is registered through the builder, before the build resumes erasures.
    try (var store = new FileDocumentStore(log)) {
      var reopened = MemorySessionRepository.builder().documents(store).tenant("acme").build();
      try (var memory = memoryWith(reopened).persistentIn(memoryDir).build()) {
        assertThat(reopened.findById("chat-1")).isNull();
        assertThat(status(memory, "req-r")).isNotEqualTo(PurgeStatus.BEGUN);

        memory.purgePending();

        assertThat(status(memory, "req-r")).isEqualTo(PurgeStatus.PURGED);
        assertThat(Files.readString(log)).doesNotContain(SSN);
      }
    }
  }

  // ------------------------------------------------------------------ third review (J1, J2, J3b)

  private static void chat(
      MemorySessionRepository repository, String owner, String id, String said) {
    SessionService service = DefaultSessionService.builder().sessionRepository(repository).build();
    service.create(
        CreateSessionRequest.builder()
            .id(id)
            .metadata(SessionAttributes.PRINCIPAL_NAME, owner)
            .build());
    service.appendMessage(id, new UserMessage(said));
  }

  @Test
  void j1ASessionOpenedAfterTheErasureSurvivesThePurgePass() {
    var repository =
        MemorySessionRepository.builder()
            .documents(new InMemoryDocumentStore())
            .tenant("acme")
            .build();
    try (var memory = memoryWith(repository).build()) {
      chat(repository, "jordan", "old", "My SSN is " + SSN + ".");
      memory.erase(JORDAN, SEGMENT, "req-1");
      assertThat(repository.findById("old")).isNull();
      chat(repository, "jordan", "new", "Book a table for Friday.");

      memory.purgePending();

      assertThat(status(memory, "req-1")).isEqualTo(PurgeStatus.PURGED);
      assertThat(repository.findById("new")).isNotNull();
    }
  }

  @Test
  void j2ASessionOpenedAfterTheErasureSurvivesARestart(@TempDir Path dir) throws Exception {
    var memoryDir = dir.resolve("memory");
    var log = dir.resolve("sessions.log");
    try (var store = new FileDocumentStore(log)) {
      var repository = MemorySessionRepository.builder().documents(store).tenant("acme").build();
      try (var memory = memoryWith(repository).persistentIn(memoryDir).build()) {
        chat(repository, "jordan", "old", "My SSN is " + SSN + ".");
        memory.erase(JORDAN, SEGMENT, "req-2");
        memory.purgePending();
        assertThat(status(memory, "req-2")).isEqualTo(PurgeStatus.PURGED);
        chat(repository, "jordan", "new", "Book a table for Friday.");
      }
    }
    try (var store = new FileDocumentStore(log)) {
      var repository = MemorySessionRepository.builder().documents(store).tenant("acme").build();
      try (var memory = memoryWith(repository).persistentIn(memoryDir).build()) {
        assertThat(status(memory, "req-2")).isEqualTo(PurgeStatus.PURGED);
        assertThat(repository.findById("new")).isNotNull();
        assertThat(repository.findById("old")).isNull();
      }
    }
  }

  @Test
  void j3bAStepThatFailsOverAnOldPurgedErasureDoesNotStopTheMemoryStarting(@TempDir Path dir) {
    var memoryDir = dir.resolve("memory");
    try (var memory =
        Memory.builder()
            .embedder(SessionFixtures.wordEmbedder())
            .purgeScheduling(false)
            .persistentIn(memoryDir)
            .build()) {
      memory.erase(JORDAN, SEGMENT, "req-old");
      memory.purgePending();
    }
    var builder =
        Memory.builder()
            .embedder(SessionFixtures.wordEmbedder())
            .purgeScheduling(false)
            .persistentIn(memoryDir);
    builder.erasureStep(
        certificate -> {
          throw new IllegalStateException("session store unreachable");
        });

    try (var memory = builder.build()) {
      // It starts; and the old erasure, whose store could not be checked, is pending again rather
      // than left certified (fourth review, K4): the next pass retries the guard.
      assertThat(status(memory, "req-old")).isEqualTo(PurgeStatus.PENDING);
      assertThat(memory.erasurePurge().guardFailures()).isEqualTo(1);
    }
  }

  @Test
  void aStepThatFailsOverABegunErasureOnStartLeavesItBegunAndTheMemoryStarts(@TempDir Path dir) {
    var memoryDir = dir.resolve("memory");
    var first =
        Memory.builder()
            .embedder(SessionFixtures.wordEmbedder())
            .purgeScheduling(false)
            .persistentIn(memoryDir);
    first.erasureStep(
        certificate -> {
          throw new IllegalStateException("step down");
        });
    try (var memory = first.build()) {
      assertThatThrownBy(() -> memory.erase(JORDAN, SEGMENT, "req-begun"));
    }
    var again =
        Memory.builder()
            .embedder(SessionFixtures.wordEmbedder())
            .purgeScheduling(false)
            .persistentIn(memoryDir);
    again.erasureStep(
        certificate -> {
          throw new IllegalStateException("step still down");
        });

    try (var memory = again.build()) {
      assertThat(status(memory, "req-begun")).isEqualTo(PurgeStatus.BEGUN);
      assertThat(memory.erasurePurge().guardFailures()).isPositive();
    }
  }

  // ------------------------------------------------------------------ fourth review (K1, K2, K4)

  @Test
  void k1AMemoryClockBehindTheWallStillErasesTheSession() {
    var repository =
        MemorySessionRepository.builder()
            .documents(new InMemoryDocumentStore())
            .tenant("acme")
            .build();
    var builder =
        memoryWith(repository)
            .clock(java.time.Clock.offset(java.time.Clock.systemUTC(), Duration.ofHours(-1)));
    try (var memory = builder.build()) {
      chat(repository, "jordan", "old", "My SSN is " + SSN + ".");

      memory.erase(JORDAN, SEGMENT, "req-k1");
      memory.purgePending();

      assertThat(repository.findById("old")).isNull();
    }
  }

  @Test
  void k2AMemoryClockAheadOfTheWallKeepsASessionOpenedAfterTheErasure() {
    var repository =
        MemorySessionRepository.builder()
            .documents(new InMemoryDocumentStore())
            .tenant("acme")
            .build();
    var builder =
        memoryWith(repository)
            .clock(java.time.Clock.offset(java.time.Clock.systemUTC(), Duration.ofHours(1)));
    try (var memory = builder.build()) {
      memory.erase(JORDAN, SEGMENT, "req-k2");
      chat(repository, "jordan", "new", "Book a table.");

      memory.purgePending();

      assertThat(repository.findById("new")).isNotNull();
    }
  }

  @Test
  void k4ARestoredBackupIsNeverServedUnderAPurgedCertificateWhenAGuardFailsOnStart(
      @TempDir Path dir) throws Exception {
    var memoryDir = dir.resolve("memory");
    var log = dir.resolve("sessions.log");
    var backup = dir.resolve("backup.log");
    try (var store = new FileDocumentStore(log)) {
      var repository = MemorySessionRepository.builder().documents(store).tenant("acme").build();
      try (var memory = memoryWith(repository).persistentIn(memoryDir).build()) {
        chat(repository, "jordan", "old", "My SSN is " + SSN + ".");
        store.compact();
        Files.copy(log, backup);
        memory.erase(JORDAN, SEGMENT, "req-k4");
        memory.purgePending();
        assertThat(status(memory, "req-k4")).isEqualTo(PurgeStatus.PURGED);
      }
    }
    // The session log is restored from the backup; another store's guard fails on this start.
    Files.copy(backup, log, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    var failing = new java.util.concurrent.atomic.AtomicBoolean(true);
    try (var store = new FileDocumentStore(log)) {
      var repository = MemorySessionRepository.builder().documents(store).tenant("acme").build();
      var builder =
          Memory.builder()
              .embedder(SessionFixtures.wordEmbedder())
              .purgeScheduling(false)
              .persistentIn(memoryDir);
      builder.erasureStep(
          certificate -> {
            if (failing.get()) {
              throw new IllegalStateException("transient");
            }
            return 0;
          });
      SessionErasure.register(builder, repository, "anonymous");
      try (var memory = builder.build()) {
        // A failing guard does not skip the guards after it: the session guard ran.
        assertThat(repository.findById("old")).isNull();
        // And the erasure is not left certified while a guard could not check its store.
        assertThat(status(memory, "req-k4")).isNotEqualTo(PurgeStatus.PURGED);

        failing.set(false);
        memory.purgePending();

        assertThat(status(memory, "req-k4")).isEqualTo(PurgeStatus.PURGED);
        assertThat(Files.readString(log)).doesNotContain(SSN);
      }
    }
  }

  // ------------------------------------------------------------------ fifth review (K5, K6)

  @Test
  void k5AnErasureFailsRatherThanCertifyWhenTheSessionStoreIsAheadOfTheMemory(@TempDir Path dir)
      throws Exception {
    // A memory without a data directory, and a session store that outlives it: after a restart
    // the memory's epoch is behind the stamps on the sessions already stored.
    var log = dir.resolve("sessions.log");
    try (var store = new FileDocumentStore(log)) {
      var repository = MemorySessionRepository.builder().documents(store).tenant("acme").build();
      try (var memory = memoryWith(repository).build()) {
        memory.erase(JORDAN, SEGMENT, "req-a");
        memory.erase(JORDAN, SEGMENT, "req-b");
        chat(repository, "jordan", "c1", "My SSN is " + SSN + ".");
      }
    }
    try (var store = new FileDocumentStore(log)) {
      var repository = MemorySessionRepository.builder().documents(store).tenant("acme").build();
      try (var memory = memoryWith(repository).build()) {
        assertThatThrownBy(() -> memory.erase(JORDAN, SEGMENT, "req-c"))
            .hasStackTraceContaining("disagree");
        try {
          memory.purgePending();
        } catch (RuntimeException expected) {
          // the roll-forward fails for the same reason
        }

        assertThat(status(memory, "req-c")).isNotEqualTo(PurgeStatus.PURGED);
      }
    }
  }

  @Test
  void k5AMemoryRestoredOlderThanTheSessionStoreNeverCertifiesAnErasure(@TempDir Path dir)
      throws Exception {
    var memoryDir = dir.resolve("memory");
    var memoryBackup = dir.resolve("memory-backup");
    var log = dir.resolve("sessions.log");
    try (var store = new FileDocumentStore(log)) {
      var repository = MemorySessionRepository.builder().documents(store).tenant("acme").build();
      try (var memory = memoryWith(repository).persistentIn(memoryDir).build()) {
        chat(repository, "casey", "warm-up", "hello");
        assertThat(memory.engine().erasureEpoch(SEGMENT)).isZero();
      }
      copyTree(memoryDir, memoryBackup);
      // A restart: a new repository for the new memory (one repository serves one memory).
      repository = MemorySessionRepository.builder().documents(store).tenant("acme").build();
      try (var memory = memoryWith(repository).persistentIn(memoryDir).build()) {
        memory.erase(JORDAN, SEGMENT, "req-a");
        memory.erase(JORDAN, SEGMENT, "req-b");
        memory.purgePending();
        chat(repository, "jordan", "c1", "My SSN is " + SSN + ".");
      }
    }
    // The memory directory is restored from the older backup; the session store is not.
    deleteTree(memoryDir);
    copyTree(memoryBackup, memoryDir);
    try (var store = new FileDocumentStore(log)) {
      var repository = MemorySessionRepository.builder().documents(store).tenant("acme").build();
      try (var memory = memoryWith(repository).persistentIn(memoryDir).build()) {
        assertThatThrownBy(() -> memory.erase(JORDAN, SEGMENT, "req-c"))
            .hasStackTraceContaining("disagree");

        assertThat(status(memory, "req-c")).isEqualTo(PurgeStatus.BEGUN);
      }
    }
  }

  private static void copyTree(Path from, Path to) throws java.io.IOException {
    try (var paths = Files.walk(from)) {
      for (var path : paths.toList()) {
        var target = to.resolve(from.relativize(path).toString());
        if (Files.isDirectory(path)) {
          Files.createDirectories(target);
        } else if (!path.getFileName().toString().equals("writer.lock")) {
          Files.copy(path, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
      }
    }
  }

  private static void deleteTree(Path root) throws java.io.IOException {
    try (var paths = Files.walk(root)) {
      for (var path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
        Files.delete(path);
      }
    }
  }

  @Test
  void k6ARepositoryServesOneMemoryAndRefusesTheErasuresOfASecond() {
    var repository =
        MemorySessionRepository.builder()
            .documents(new InMemoryDocumentStore())
            .tenant("acme")
            .build();
    try (var first = memoryWith(repository).build();
        var second = memoryWith(repository).build()) {
      assertThat(repository.erasedBy(first)).isTrue();
      assertThat(repository.erasedBy(second)).isFalse();
      assertThat(repository.refused(second)).isTrue();
      // The second memory's erasures are refused, never certified over this repository, so they
      // raise no epoch the sessions would be stamped from.
      for (int i = 0; i < 3; i++) {
        var request = "second-" + i;
        assertThatThrownBy(() -> second.erase(JORDAN, SEGMENT, request))
            .hasStackTraceContaining("serves another Memory");
        assertThat(status(second, request)).isEqualTo(PurgeStatus.BEGUN);
      }
      chat(repository, "jordan", "c1", "My SSN is " + SSN + ".");

      // Stamped from the memory it serves, so the first memory's erasure removes the session.
      first.erase(JORDAN, SEGMENT, "first-1");
      first.purgePending();
      assertThat(repository.findById("c1")).isNull();
      assertThat(status(first, "first-1")).isEqualTo(PurgeStatus.PURGED);
    }
  }
}
