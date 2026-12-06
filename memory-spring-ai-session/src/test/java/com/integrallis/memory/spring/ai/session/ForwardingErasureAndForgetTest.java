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

import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.session.CreateSessionRequest;
import org.springframework.ai.session.DefaultSessionService;
import org.springframework.ai.session.EventFilter;
import org.springframework.ai.session.SessionAttributes;
import org.springframework.ai.session.SessionEvent;
import org.springframework.ai.session.compaction.CompactionRequest;
import org.springframework.ai.session.compaction.WindowCompactionStrategy;

/**
 * Review of #445 (probes P4, P5, P7): what memory erased, forgot or already took must never come
 * back from the Spring AI session log, and an erasure reaches that log. The strategy is run more
 * than once over one view, as Spring AI does when a concurrent append overtakes its write.
 */
class ForwardingErasureAndForgetTest {

  private static final Principal JORDAN = Principal.user("jordan", "acme");
  private static final MemoryScope SEGMENT = MemoryScope.of("acme", "jordan");
  private static final MemoryScope SCOPE = SEGMENT.withSession("chat-1");

  private final Memory memory = Memory.builder().embedder(SessionFixtures.wordEmbedder()).build();
  private MemorySessionRepository repository =
      MemorySessionRepository.builder()
          .documents(new InMemoryDocumentStore())
          .tenant("acme")
          .build();

  @AfterEach
  void tearDown() {
    memory.close();
    repository.close();
  }

  /** Four turns in chat-1, the first saying {@code first}; the view a compaction would see. */
  private CompactionRequest conversation(String first) {
    var service = DefaultSessionService.builder().sessionRepository(repository).build();
    service.create(
        CreateSessionRequest.builder()
            .id("chat-1")
            .metadata(SessionAttributes.PRINCIPAL_NAME, "jordan")
            .build());
    for (int i = 0; i < 4; i++) {
      service.appendEvent(
          SessionEvent.builder()
              .id("u" + i)
              .sessionId("chat-1")
              .message(new UserMessage(i == 0 ? first : "t" + i))
              .build());
      service.appendEvent(
          SessionEvent.builder()
              .id("a" + i)
              .sessionId("chat-1")
              .message(new AssistantMessage("ok " + i))
              .build());
    }
    return CompactionRequest.of(
        repository.findById("chat-1"), repository.findEvents("chat-1", EventFilter.active()));
  }

  private ForwardingCompactionStrategy strategy() {
    return ForwardingCompactionStrategy.builder()
        .delegate(WindowCompactionStrategy.builder().lastTurns(1).build())
        .memory(memory)
        .repository(repository)
        .defaultSubject("anonymous")
        .build();
  }

  private List<String> workingMemory() {
    return memory.session(SCOPE).map(m -> m.messages()).orElse(List.<MemoryMessage>of()).stream()
        .map(MemoryMessage::content)
        .toList();
  }

  @Test
  void p4AnErasedTurnIsNotForwardedAgain() {
    var request = conversation("My SSN is 123-45-6789.");
    strategy().compact(request);
    assertThat(workingMemory()).contains("My SSN is 123-45-6789.");

    memory.erase(JORDAN, SEGMENT, "req-1");
    strategy().compact(request);

    assertThat(workingMemory()).noneMatch(c -> c.contains("123-45-6789"));
  }

  @Test
  void p4ATurnFromBeforeAnErasureIsNeverForwardedEvenIfItWasNotYet() {
    var request = conversation("My SSN is 123-45-6789.");
    memory.erase(JORDAN, SEGMENT, "req-1");

    strategy().compact(request);

    assertThat(workingMemory()).noneMatch(c -> c.contains("123-45-6789"));
  }

  @Test
  void p5ATurnAlreadyForwardedIsNotForwardedAgainAfterWorkingMemoryIsCleared() {
    var request = conversation("fact zero");
    strategy().compact(request);
    memory.clearSession(SCOPE);

    strategy().compact(request);

    assertThat(workingMemory()).isEmpty();
  }

  @Test
  void p7AForgottenTurnIsNotForwardedAgain() {
    var request = conversation("my secret is swordfish");
    strategy().compact(request);
    var turn =
        memory.session(SCOPE).orElseThrow().messages().stream()
            .filter(m -> "u0".equals(m.id()))
            .findFirst()
            .orElseThrow();
    memory.sessions().forgetTurn(SCOPE, turn.turnId(), Optional.empty(), Instant.now());

    strategy().compact(request);

    assertThat(workingMemory()).noneMatch(c -> c.contains("swordfish"));
  }

  @Test
  void theLedgerOutlivesARestartOfTheSessionStore(@TempDir Path directory) {
    repository.close();
    repository = MemorySessionRepository.builder().persistentIn(directory).tenant("acme").build();
    var request = conversation("fact zero");
    strategy().compact(request);
    memory.clearSession(SCOPE);
    repository.close();
    repository = MemorySessionRepository.builder().persistentIn(directory).tenant("acme").build();

    strategy().compact(request);

    assertThat(workingMemory()).isEmpty();
  }

  @Test
  void anErasureDeletesThePrincipalsSpringSessionsAndTheirWordsLeaveTheDisk(@TempDir Path directory)
      throws Exception {
    repository.close();
    repository = MemorySessionRepository.builder().persistentIn(directory).tenant("acme").build();
    var builder = Memory.builder().embedder(SessionFixtures.wordEmbedder());
    SessionErasure.register(builder, repository, "anonymous");
    var erasing = builder.build();
    conversation("My SSN is 123-45-6789.");
    var service = DefaultSessionService.builder().sessionRepository(repository).build();
    service.create(
        CreateSessionRequest.builder()
            .id("chat-other")
            .metadata(SessionAttributes.PRINCIPAL_NAME, "casey")
            .build());
    service.appendMessage("chat-other", new UserMessage("casey's turn"));

    try (erasing) {
      erasing.erase(JORDAN, SEGMENT, "req-1");
    }

    assertThat(repository.findById("chat-1")).isNull();
    assertThat(repository.findEvents("chat-1", EventFilter.all())).isEmpty();
    assertThat(repository.findById("chat-other")).isNotNull();
    var log = Files.readString(directory.resolve("sessions.log"));
    assertThat(log).doesNotContain("123-45-6789").contains("casey's turn");
  }
}
