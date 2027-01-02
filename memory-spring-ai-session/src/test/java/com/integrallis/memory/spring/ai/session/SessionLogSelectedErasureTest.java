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

import com.integrallis.memory.api.erasure.PurgeStatus;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.session.CreateSessionRequest;
import org.springframework.ai.session.DefaultSessionService;
import org.springframework.ai.session.EventFilter;
import org.springframework.ai.session.SessionAttributes;
import org.springframework.ai.session.SessionEvent;

/**
 * #871: a selected erasure of the session log, on a real store. An erased event leaves a tombstone,
 * so the same event id cannot be appended again; a store restored from before the erasure is erased
 * again by the next purge pass, which then certifies it.
 */
class SessionLogSelectedErasureTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final Principal OWNER = Principal.user("jordan", "acme");
  private static final String SECRET = "Quillmarsh562";

  private final InMemoryDocumentStore store = new InMemoryDocumentStore();
  private final MemorySessionRepository repository =
      MemorySessionRepository.builder().documents(store).tenant("acme").build();
  private final Memory memory =
      SessionErasure.register(
              Memory.builder().embedder(SessionFixtures.wordEmbedder()).purgeScheduling(false),
              repository,
              "guest")
          .build();
  private final DefaultSessionService service =
      DefaultSessionService.builder().sessionRepository(repository).build();

  @AfterEach
  void tearDown() {
    memory.close();
    repository.close();
  }

  private static SessionEvent event(String id, Message message) {
    return SessionEvent.builder().id(id).sessionId("chat-1").message(message).build();
  }

  private List<SessionEvent> roundTrip() {
    return List.of(
        event("e1", new UserMessage("What is in " + SECRET + ".png?")),
        event(
            "e2",
            AssistantMessage.builder()
                .toolCalls(List.of(new AssistantMessage.ToolCall("c1", "function", "lookup", "{}")))
                .build()),
        event(
            "e3",
            ToolResponseMessage.builder()
                .responses(
                    List.of(
                        new ToolResponseMessage.ToolResponse("c1", "lookup", SECRET + " badge")))
                .build()),
        event("e4", new AssistantMessage("It is the " + SECRET + " badge.")));
  }

  private boolean logHolds(String text) {
    return repository.findEvents("chat-1", EventFilter.all()).stream()
        .anyMatch(
            event ->
                event.hasMessage()
                    && (String.valueOf(event.getMessage().getText()).contains(text)
                        || (event.getMessage() instanceof ToolResponseMessage results
                            && results.getResponses().stream()
                                .anyMatch(r -> r.responseData().contains(text)))));
  }

  private boolean storeHolds(String text) {
    return store.keysWithPrefix("").stream()
        .anyMatch(key -> store.get(key).orElse("").contains(text));
  }

  private void converse() {
    service.create(
        CreateSessionRequest.builder()
            .id("chat-1")
            .metadata(SessionAttributes.PRINCIPAL_NAME, "jordan")
            .build());
    roundTrip().forEach(service::appendEvent);
    var events = repository.findEvents("chat-1", EventFilter.all());
    new WorkingMemoryTurns(memory, repository, "guest")
        .append(
            repository.findById("chat-1"),
            events,
            events.stream().map(SessionEvent::getId).collect(Collectors.toSet()));
  }

  /**
   * A memory built with the session log reads its turns' tool-call ids before this process captured
   * anything: turns an earlier process wrote, with their ids, are erasable at once.
   */
  @Test
  void aBuiltMemoryReadsToolCallIdsBeforeAnyCapture() {
    var scope = JORDAN.withSession("chat-9");
    for (var round = 0; round < 2; round++) {
      memory.append(
          OWNER,
          scope,
          com.integrallis.memory.api.model.MemoryMessage.user(
                  "Round " + round + " " + SECRET, java.time.Instant.EPOCH.plusSeconds(4 * round))
              .withId("u" + round));
      memory.append(
          OWNER,
          scope,
          new com.integrallis.memory.api.model.MemoryMessage(
                  com.integrallis.memory.api.model.MemoryMessage.Role.ASSISTANT,
                  "tool call lookup {}",
                  java.time.Instant.EPOCH.plusSeconds(4 * round + 1),
                  Optional.empty())
              .withId("c" + round),
          java.util.Map.of(
              WorkingMemoryTurns.TOOL_CALL_IDS, WorkingMemoryTurns.encode(List.of("000000000"))));
      memory.append(
          OWNER,
          scope,
          new com.integrallis.memory.api.model.MemoryMessage(
                  com.integrallis.memory.api.model.MemoryMessage.Role.TOOL,
                  "tool result lookup: " + SECRET,
                  java.time.Instant.EPOCH.plusSeconds(4 * round + 2),
                  Optional.empty())
              .withId("t" + round),
          java.util.Map.of(
              WorkingMemoryTurns.TOOL_CALL_IDS, WorkingMemoryTurns.encode(List.of("000000000"))));
      memory.append(
          OWNER,
          scope,
          com.integrallis.memory.api.model.MemoryMessage.assistant(
                  "It is " + SECRET, java.time.Instant.EPOCH.plusSeconds(4 * round + 3))
              .withId("a" + round));
    }

    var certificate = memory.eraseRecords(OWNER, JORDAN, "jordan", Optional.empty(), "offboard");

    assertThat(certificate.complete()).isTrue();
    assertThat(memory.session(scope).map(m -> m.messages()).orElse(List.of()))
        .noneMatch(turn -> turn.content().contains(SECRET));
    assertThat(memory.session(scope).map(m -> m.data().keySet()).orElse(Set.of()))
        .noneMatch(key -> key.startsWith(WorkingMemoryTurns.TOOL_CALL_IDS));
  }

  /** Turn data under a prefix nobody registered would be unclassified: the append refuses it. */
  @Test
  void anUnregisteredTurnDataPrefixIsRefused() {
    var scope = JORDAN.withSession("chat-8");
    org.assertj.core.api.Assertions.assertThatThrownBy(
            () ->
                memory.append(
                    OWNER,
                    scope,
                    com.integrallis.memory.api.model.MemoryMessage.user(
                        "hello", java.time.Instant.EPOCH),
                    java.util.Map.of("nobody.registered:", "x")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("not a registered turn-data prefix");
    assertThat(memory.session(scope)).isEmpty();
  }

  @Test
  void anErasedEventCannotBeAppendedAgain() {
    converse();
    memory.eraseRecords(OWNER, JORDAN, "jordan", Optional.empty(), "offboard");
    memory.purgePending();
    assertThat(storeHolds(SECRET)).isFalse();

    try {
      service.appendEvent(event("e1", new UserMessage("Again: " + SECRET)));
    } catch (RuntimeException refused) {
      // Refused or ignored: either way the id stays taken.
    }
    assertThat(logHolds(SECRET)).isFalse();
    assertThat(storeHolds(SECRET)).isFalse();
  }

  @Test
  void aStoreRestoredFromBeforeTheErasureIsErasedAgain() {
    converse();
    var backup = new LinkedHashMap<String, String>();
    store.keysWithPrefix("").forEach(key -> backup.put(key, store.get(key).orElseThrow()));

    memory.eraseRecords(OWNER, JORDAN, "jordan", Optional.empty(), "offboard");
    memory.purgePending();
    assertThat(memory.erasureStatus("acme", "offboard").orElseThrow().purgeStatus())
        .isEqualTo(PurgeStatus.PURGED);
    assertThat(storeHolds(SECRET)).isFalse();

    backup.forEach(store::put);
    assertThat(logHolds(SECRET)).isTrue();
    // A restored store is re-checked by the restore guards: every erasure the ledger holds.
    memory.erasurePurge().resume();

    assertThat(logHolds(SECRET)).isFalse();
    assertThat(storeHolds(SECRET)).isFalse();
    assertThat(Set.copyOf(repository.findEvents("chat-1", EventFilter.all()))).isEmpty();
  }
}
