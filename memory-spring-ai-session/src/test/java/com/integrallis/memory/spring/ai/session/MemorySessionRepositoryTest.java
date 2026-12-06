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
}
