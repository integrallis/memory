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

import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.store.embedded.FileDocumentStore;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import com.integrallis.memory.store.embedded.StoreDirectoryLock;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.session.EventFilter;
import org.springframework.ai.session.EventQuery;
import org.springframework.ai.session.Session;
import org.springframework.ai.session.SessionAttributes;
import org.springframework.ai.session.SessionEvent;

/**
 * What the Spring AI contract cannot say about this repository (#444): sessions are scoped to a
 * memory tenant, the principal attribute maps onto memory's principal, and the log survives a
 * restart of the store.
 */
class MemorySessionRepositoryTest {

  private static Session owned(String id, String principal) {
    return Session.builder().id(id).metadata(SessionAttributes.PRINCIPAL_NAME, principal).build();
  }

  private static SessionEvent said(String sessionId, String text) {
    return SessionEvent.builder().sessionId(sessionId).message(new UserMessage(text)).build();
  }

  @Test
  void aSessionIsNeverReadableFromAnotherTenantOfTheSameStore() {
    var store = new InMemoryDocumentStore();
    var acme = MemorySessionRepository.builder().documents(store).tenant("acme").build();
    var globex = MemorySessionRepository.builder().documents(store).tenant("globex").build();
    acme.save(owned("chat-1", "jordan"));
    acme.appendEvent(said("chat-1", "my invoice number is 42"));

    // The same id, the same principal value, the same keyword: nothing crosses the tenant line.
    assertThat(globex.findById("chat-1")).isNull();
    assertThat(globex.findByMetadata(SessionAttributes.PRINCIPAL_NAME, "jordan")).isEmpty();
    assertThat(globex.findEvents("chat-1", EventFilter.all())).isEmpty();
    assertThat(globex.searchEvents("chat-1", EventQuery.keyword("invoice"))).isEmpty();
    assertThat(globex.getEventVersion("chat-1")).isZero();
    assertThatThrownBy(() -> globex.appendEvent(said("chat-1", "planted")))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> globex.appendEvents("chat-1", List.of(said("chat-1", "planted")), 1))
        .isInstanceOf(IllegalArgumentException.class);

    // Deleting, expiring or creating the id in the other tenant leaves this one's session alone.
    globex.delete("chat-1");
    globex.deleteExpiredSessions(Instant.now().plusSeconds(86_400L * 365 * 100));
    assertThat(globex.saveIfAbsent(owned("chat-1", "mallory"))).isTrue();
    globex.appendEvent(said("chat-1", "theirs"));

    assertThat(SessionAttributes.principalName(acme.findById("chat-1"))).isEqualTo("jordan");
    assertThat(acme.findEvents("chat-1", EventFilter.all()))
        .extracting(e -> e.getMessage().getText())
        .containsExactly("my invoice number is 42");
    assertThat(acme.getEventVersion("chat-1")).isEqualTo(1);
    assertThat(globex.findEvents("chat-1", EventFilter.all()))
        .extracting(e -> e.getMessage().getText())
        .containsExactly("theirs");
  }

  @Test
  void theSessionPrincipalMapsOntoMemorysPrincipalAndScopeInTheRepositorysTenant() {
    var repository =
        MemorySessionRepository.builder()
            .documents(new InMemoryDocumentStore())
            .tenant("acme")
            .build();
    var session = repository.save(owned("chat-7", "jordan"));

    assertThat(repository.tenant()).isEqualTo("acme");
    assertThat(repository.principalOf(session)).contains(Principal.user("jordan", "acme"));
    assertThat(repository.scopeOf(session))
        .contains(MemoryScope.of("acme", "jordan").withSession("chat-7"));

    var anonymous = repository.save(Session.builder().id("chat-8").build());
    assertThat(repository.principalOf(anonymous)).isEmpty();
    assertThat(repository.scopeOf(anonymous)).isEmpty();
  }

  @Test
  void theLogAndItsVersionSurviveReopeningThePersistentStore(@TempDir Path directory) {
    try (var first =
        MemorySessionRepository.builder().persistentIn(directory).tenant("acme").build()) {
      first.save(
          Session.builder()
              .id("chat-1")
              .expiresAt(Instant.parse("2030-01-01T00:00:00Z"))
              .metadata(SessionAttributes.PRINCIPAL_NAME, "jordan")
              .build());
      first.appendEvent(said("chat-1", "remember the blue door"));
      first.appendEvents(
          "chat-1",
          List.of(
              SessionEvent.builder()
                  .sessionId("chat-1")
                  .message(new AssistantMessage("noted"))
                  .build()),
          1);
    }

    try (var reopened =
        MemorySessionRepository.builder().persistentIn(directory).tenant("acme").build()) {
      var session = reopened.findById("chat-1");
      assertThat(session).isNotNull();
      assertThat(session.expiresAt()).isEqualTo(Instant.parse("2030-01-01T00:00:00Z"));
      assertThat(reopened.getEventVersion("chat-1")).isEqualTo(2);
      assertThat(reopened.findEvents("chat-1", EventFilter.all()))
          .extracting(e -> e.getMessage().getText())
          .containsExactly("remember the blue door", "noted");
    }
  }

  @Test
  void aPersistentRepositoryHoldsItsDirectoryAgainstASecondWriter(@TempDir Path directory) {
    try (var repository =
        MemorySessionRepository.builder().persistentIn(directory).tenant("acme").build()) {
      assertThat(repository.tenant()).isEqualTo("acme");
      assertThatThrownBy(
              () ->
                  MemorySessionRepository.builder().persistentIn(directory).tenant("acme").build())
          .isInstanceOf(StoreDirectoryLock.BusyException.class);
    }
    // Released on close.
    MemorySessionRepository.builder().persistentIn(directory).tenant("acme").build().close();
  }

  @Test
  void anEventIsDurableOnlyOnceItsSessionRecordCommitsIt(@TempDir Path directory) {
    // A crash between writing an event and committing the session record leaves the event in the
    // log under a sequence number the session does not count. It must stay invisible, and must
    // not make a later append of that id look like a replay.
    var log = directory.resolve("sessions.log");
    try (var store = new FileDocumentStore(log)) {
      var repository = MemorySessionRepository.builder().documents(store).tenant("acme").build();
      repository.save(owned("chat-1", "jordan"));
      repository.appendEvent(said("chat-1", "committed"));
      // An append writes the event, its id, then the session record that commits both: the
      // process dies halfway through that third record.
      var records = new java.util.concurrent.atomic.AtomicInteger();
      store.midRecordHook(
          () -> {
            if (records.incrementAndGet() == 3) {
              throw new IllegalStateException("crash");
            }
          });
      assertThatThrownBy(
              () ->
                  repository.appendEvent(
                      SessionEvent.builder()
                          .id("torn")
                          .sessionId("chat-1")
                          .message(new UserMessage("torn"))
                          .build()))
          .hasMessage("crash");
      store.midRecordHook(null);
    }
    try (var store = new FileDocumentStore(log)) {
      var repository = MemorySessionRepository.builder().documents(store).tenant("acme").build();
      assertThat(repository.findEvents("chat-1", EventFilter.all()))
          .extracting(e -> e.getMessage().getText())
          .containsExactly("committed");
      assertThat(repository.getEventVersion("chat-1")).isEqualTo(1);

      repository.appendEvent(
          SessionEvent.builder()
              .id("torn")
              .sessionId("chat-1")
              .message(new UserMessage("retried"))
              .build());
      assertThat(repository.findEvents("chat-1", EventFilter.all()))
          .extracting(e -> e.getMessage().getText())
          .containsExactly("committed", "retried");
      assertThat(repository.getEventVersion("chat-1")).isEqualTo(2);
    }
  }

  @Test
  void twoSessionsRacingForOneEventIdNeverBothTakeIt() throws Exception {
    // Review probe P1: the id index was checked under the per-session lock only, so two sessions
    // could both find an id free and both write it (294 of 300 rounds).
    int bothTook = 0;
    var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
    try {
      for (int round = 0; round < 300; round++) {
        var repository =
            MemorySessionRepository.builder()
                .documents(new InMemoryDocumentStore())
                .tenant("acme")
                .build();
        repository.save(owned("s-a", "jordan"));
        repository.save(owned("s-b", "jordan"));
        var barrier = new java.util.concurrent.CyclicBarrier(2);
        var took = new java.util.concurrent.atomic.AtomicInteger();
        var done = new java.util.ArrayList<java.util.concurrent.Future<?>>();
        for (var sessionId : List.of("s-a", "s-b")) {
          done.add(
              pool.submit(
                  () -> {
                    barrier.await();
                    try {
                      repository.appendEvent(
                          SessionEvent.builder()
                              .id("dup")
                              .sessionId(sessionId)
                              .message(new UserMessage("x"))
                              .build());
                      took.incrementAndGet();
                    } catch (IllegalStateException refused) {
                      // the loser is refused, as the interface says
                    }
                    return null;
                  }));
        }
        for (var future : done) {
          future.get(10, java.util.concurrent.TimeUnit.SECONDS);
        }
        if (took.get() != 1) {
          bothTook++;
        }
      }
    } finally {
      pool.shutdownNow();
    }
    assertThat(bothTook).isZero();
  }

  @Test
  void deletingOneSessionKeepsTheIdIndexOfASessionWhoseIdEndsTheSame() {
    // Review probe P2: the index cleanup matched "<seq> <session>" by suffix, so deleting "b"
    // removed the index entry of an event of "a b", and replaying it then appended it twice.
    var repository =
        MemorySessionRepository.builder()
            .documents(new InMemoryDocumentStore())
            .tenant("acme")
            .build();
    repository.save(owned("a b", "jordan"));
    repository.save(owned("b", "jordan"));
    var e1 =
        SessionEvent.builder().id("e1").sessionId("a b").message(new UserMessage("hello")).build();
    repository.appendEvent(e1);
    repository.appendEvent(said("b", "x"));

    repository.delete("b");
    repository.appendEvent(e1);

    assertThat(repository.findEvents("a b", EventFilter.all())).hasSize(1);
    assertThat(repository.getEventVersion("a b")).isEqualTo(1);
  }

  @Test
  void aDeletedSessionsWordsAreGoneFromTheFileOnceDeletesReachTheThreshold(@TempDir Path directory)
      throws Exception {
    // Second review: a compaction per delete made per-conversation deletes quadratic; deletes now
    // compact every few, and an erasure compacts at once (SessionErasureCertificationTest).
    try (var repository =
        MemorySessionRepository.builder()
            .persistentIn(directory)
            .tenant("acme")
            .compactEvery(1_000, 2)
            .build()) {
      repository.save(owned("chat-1", "jordan"));
      repository.appendEvent(said("chat-1", "my passport number is X1234567"));
      repository.save(owned("chat-2", "jordan"));
      repository.appendEvent(said("chat-2", "kept"));
      repository.save(owned("chat-3", "jordan"));

      repository.delete("chat-1");
      repository.delete("chat-3");

      var log = java.nio.file.Files.readString(directory.resolve("sessions.log"));
      assertThat(log).doesNotContain("X1234567").contains("kept");
    }
  }

  @Test
  void deletesCompactEveryFewNotEachTime() {
    var store = new SessionErasureCertificationTest.FaultyStore(new InMemoryDocumentStore());
    var repository =
        MemorySessionRepository.builder()
            .documents(store)
            .tenant("acme")
            .compactEvery(1_000, 3)
            .build();
    for (var id : List.of("a", "b", "c")) {
      repository.save(owned(id, "jordan"));
    }

    repository.delete("a");
    repository.delete("b");
    assertThat(store.compactions.get()).isZero();
    repository.delete("c");
    assertThat(store.compactions.get()).isEqualTo(1);
  }

  @Test
  void aReplayedAppendDoesNotCountTowardsCompactionAndASaveDoes() {
    var store = new SessionErasureCertificationTest.FaultyStore(new InMemoryDocumentStore());
    var repository =
        MemorySessionRepository.builder()
            .documents(store)
            .tenant("acme")
            .compactEvery(3, 1_000)
            .build();
    repository.save(owned("chat-1", "jordan")); // 1
    var event =
        SessionEvent.builder().id("e1").sessionId("chat-1").message(new UserMessage("x")).build();
    repository.appendEvent(event); // 2
    repository.appendEvent(event); // a replay: writes nothing
    repository.appendEvent(event);
    assertThat(store.compactions.get()).isZero();

    repository.save(owned("chat-1", "jordan")); // 3: the session record is rewritten
    assertThat(store.compactions.get()).isEqualTo(1);
  }

  @Test
  void erasingASegmentCompactsAtOnceAndOnlyWhenItDeletedSomething() {
    var store = new SessionErasureCertificationTest.FaultyStore(new InMemoryDocumentStore());
    var repository = MemorySessionRepository.builder().documents(store).tenant("acme").build();
    repository.save(owned("chat-1", "jordan"));

    assertThat(
            repository.eraseSegment(
                MemoryScope.of("acme", "casey"), "guest", Instant.now(), Long.MAX_VALUE))
        .isZero();
    assertThat(store.compactions.get()).isZero();

    assertThat(
            repository.eraseSegment(
                MemoryScope.of("acme", "jordan"), "guest", Instant.now(), Long.MAX_VALUE))
        .isEqualTo(1);
    assertThat(store.compactions.get()).isEqualTo(1);
  }

  @Test
  void anExpiredSessionsWordsAreGoneFromTheFileOnDisk(@TempDir Path directory) throws Exception {
    try (var repository =
        MemorySessionRepository.builder().persistentIn(directory).tenant("acme").build()) {
      repository.save(
          Session.builder()
              .id("chat-1")
              .expiresAt(Instant.parse("2020-01-01T00:00:00Z"))
              .metadata(SessionAttributes.PRINCIPAL_NAME, "jordan")
              .build());
      repository.appendEvent(said("chat-1", "my passport number is X1234567"));

      assertThat(repository.deleteExpiredSessions(Instant.now())).isEqualTo(1);

      var log = java.nio.file.Files.readString(directory.resolve("sessions.log"));
      assertThat(log).doesNotContain("X1234567");
    }
  }

  @Test
  void j5ADeletedSessionsWordsLeaveTheDiskWhenTheRepositoryCloses(@TempDir Path directory)
      throws Exception {
    var log = directory.resolve("sessions.log");
    try (var store = new FileDocumentStore(log)) {
      var repository = MemorySessionRepository.builder().documents(store).tenant("acme").build();
      repository.save(owned("c", "jordan"));
      repository.appendEvent(said("c", "my passport number is X1234567"));
      repository.delete("c");

      repository.close();

      assertThat(java.nio.file.Files.readString(log)).doesNotContain("X1234567");
    }
  }

  @Test
  void j5TheDeleteCountOutlivesARestartSoAThresholdIsNeverMissed(@TempDir Path directory)
      throws Exception {
    var log = directory.resolve("sessions.log");
    try (var store = new FileDocumentStore(log)) {
      var repository =
          MemorySessionRepository.builder()
              .documents(store)
              .tenant("acme")
              .compactEvery(1_000, 2)
              .build();
      repository.save(owned("c", "jordan"));
      repository.appendEvent(said("c", "my passport number is X1234567"));
      repository.save(owned("d", "jordan"));
      repository.delete("c");
      // The process dies: the repository is never closed.
    }
    try (var store = new FileDocumentStore(log)) {
      var repository =
          MemorySessionRepository.builder()
              .documents(store)
              .tenant("acme")
              .compactEvery(1_000, 2)
              .build();
      repository.delete("d");

      assertThat(java.nio.file.Files.readString(log)).doesNotContain("X1234567");
    }
  }

  @Test
  void aRemovalListenerHearsEverySessionRemovedHoweverItIsRemoved() {
    // Third review: what is derived from a session's words and kept beside it (the capture
    // hand-off, the embedding cache) must leave with it, an erasure included.
    var repository =
        MemorySessionRepository.builder()
            .documents(new InMemoryDocumentStore())
            .tenant("acme")
            .build();
    var heard = new java.util.concurrent.CopyOnWriteArrayList<String>();
    repository.onRemoved(heard::add);
    repository.save(owned("deleted", "jordan"));
    repository.save(
        Session.builder()
            .id("expired")
            .expiresAt(Instant.parse("2020-01-01T00:00:00Z"))
            .metadata(SessionAttributes.PRINCIPAL_NAME, "casey")
            .build());
    repository.save(owned("erased", "sam"));

    repository.delete("deleted");
    repository.deleteExpiredSessions(Instant.now());
    repository.eraseSegment(MemoryScope.of("acme", "sam"), "guest", Instant.now(), Long.MAX_VALUE);

    assertThat(heard).containsExactly("deleted", "expired", "erased");
  }
}
