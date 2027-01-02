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

import com.integrallis.memory.api.erasure.ErasureCertificate;
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.core.WorkingMemorySessions;
import com.integrallis.memory.facade.Memory;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.session.EventFilter;
import org.springframework.ai.session.Session;
import org.springframework.ai.session.SessionEvent;

/**
 * Spring AI session events as working-memory turns: the one conversion and the one write the
 * session paths use (#445, and capture from the log, #446).
 *
 * <p><b>Each event at most once, ever</b> (#445 review). A persistent ledger, kept with the session
 * in {@link MemorySessionRepository}, records every event id memory has taken, or decided never to
 * take. An id in the ledger is never appended again, whatever working memory holds now: a cleared
 * session, a fold, an idle expiry or a forgotten turn does not bring a turn back from the Spring AI
 * log.
 *
 * <p><b>Nothing from before an erasure.</b> The ledger also records the segment's erasure epoch.
 * When the segment has been erased since the ledger was last written, every event the log held
 * before is marked never to take; for a session with no ledger yet, the same is done when the
 * session was created at or before the segment's latest erasure. Only the events being appended now
 * ({@code fresh}) are exempt. {@link SessionErasure} deletes the erased principal's sessions
 * outright; this rule covers a log the erasure did not reach.
 *
 * <p>Turns are written through the facade ({@link Memory#append(Principal, MemoryScope,
 * MemoryMessage)}), as the session's owner, so the facade's write checks apply. Each turn's id is
 * its event id.
 */
final class WorkingMemoryTurns {

  private final Memory memory;
  private final MemorySessionRepository repository;
  private final String defaultSubject;

  /**
   * Prefix of the session data naming a turn's tool-call ids (#871): an assistant turn's calls, or
   * the calls a tool turn answers, base64url-encoded and comma-separated, after the turn's id.
   */
  static final String TOOL_CALL_IDS = "spring-ai-session.toolCalls:";

  /**
   * Registers this module's turn data with {@code sessions}: kept with its turn, and read as
   * tool-call ids by author erasure ({@link WorkingMemorySessions#registerToolCallIds}).
   */
  static void register(WorkingMemorySessions sessions) {
    sessions.registerTurnData(TOOL_CALL_IDS);
    sessions.registerToolCallIds(TOOL_CALL_IDS, WorkingMemoryTurns::decode);
  }

  /** The tool-call ids a message opens (an assistant's calls) or answers (a tool response). */
  static List<String> toolCallIds(Message message) {
    var ids = new ArrayList<String>();
    if (message instanceof AssistantMessage assistant && assistant.hasToolCalls()) {
      for (var call : assistant.getToolCalls()) if (call.id() != null) ids.add(call.id());
    }
    if (message instanceof ToolResponseMessage results) {
      for (var response : results.getResponses()) if (response.id() != null) ids.add(response.id());
    }
    ids.removeIf(String::isBlank);
    return ids;
  }

  static String encode(List<String> ids) {
    var encoder = java.util.Base64.getUrlEncoder().withoutPadding();
    return ids.stream()
        .map(id -> encoder.encodeToString(id.getBytes(java.nio.charset.StandardCharsets.UTF_8)))
        .collect(Collectors.joining(","));
  }

  static Set<String> decode(String value) {
    var decoder = java.util.Base64.getUrlDecoder();
    var ids = new HashSet<String>();
    if (!value.isEmpty())
      for (var one : value.split(",", -1))
        ids.add(new String(decoder.decode(one), java.nio.charset.StandardCharsets.UTF_8));
    return ids;
  }

  WorkingMemoryTurns(Memory memory, MemorySessionRepository repository, String defaultSubject) {
    this.memory = Objects.requireNonNull(memory, "memory");
    register(memory.sessions());
    this.repository = Objects.requireNonNull(repository, "repository");
    this.defaultSubject = Objects.requireNonNull(defaultSubject, "defaultSubject");
  }

  /**
   * Runs {@code body} under working memory's lock for {@code sessionId}'s scope (#871): how a log
   * append and its capture are one step, so no erasure falls between them.
   */
  <T> T serialized(String sessionId, java.util.function.Supplier<T> body) {
    var session = repository.findById(sessionId);
    return session == null ? body.get() : memory.sessions().serialized(scopeOf(session), body);
  }

  /** The working-memory session a Spring AI session's turns belong to. */
  MemoryScope scopeOf(Session session) {
    return SessionScopes.principalOr(repository, defaultSubject).apply(session);
  }

  /** Who writes a session's turns: its owner, or the default subject in the repository's tenant. */
  Principal ownerOf(Session session) {
    return repository
        .principalOf(session)
        .orElseGet(() -> Principal.user(defaultSubject, repository.tenant()));
  }

  /**
   * Appends the message events to the session's working memory, each at most once ever, and never
   * one from before an erasure; see the class documentation.
   *
   * @param fresh the ids of events appended to the log just now, which no erasure can predate
   * @return the turns appended
   */
  List<MemoryMessage> append(Session session, List<SessionEvent> events, Set<String> fresh) {
    var scope = scopeOf(session);
    var owner = ownerOf(session);
    var appended = new ArrayList<MemoryMessage>();
    // Working memory's lock first, then the repository's: the order an erasure takes them in.
    memory
        .sessions()
        .serialized(
            scope,
            () -> {
              // An erasure deletes the session under the segment's exclusion, which this lock
              // waits for: a session gone by now was erased (or deleted) while its events were
              // being decided, and none of them is written back (#445 review, P8, P14).
              if (repository.findById(session.id()) == null) {
                return null;
              }
              var epoch = memory.engine().erasureEpoch(scope);
              var ledger = repository.ledger(session.id());
              var handled = new HashSet<>(ledger.handled());
              var decided = new ArrayList<String>();
              if (erasedSince(session, scope, ledger, epoch)) {
                for (var old : repository.findEvents(session.id(), EventFilter.all())) {
                  if (!fresh.contains(old.getId()) && handled.add(old.getId())) {
                    decided.add(old.getId());
                  }
                }
                // Whatever is being appended now and was not appended just now predates it too.
                for (var event : events) {
                  if (!fresh.contains(event.getId()) && handled.add(event.getId())) {
                    decided.add(event.getId());
                  }
                }
              }
              var now = Instant.now();
              var held = heldIds(scope, now);
              for (var event : events) {
                if (!event.hasMessage() || event.isSynthetic() || handled.contains(event.getId())) {
                  continue;
                }
                handled.add(event.getId());
                decided.add(event.getId());
                if (held.contains(event.getId())) {
                  continue;
                }
                // Erased from the log, or written before an erasure of its author (#871): never
                // taken in, however late it is captured.
                if (repository.erasedEvent(session.id(), event.getId())) {
                  continue;
                }
                var message = toMemoryMessage(event);
                if (message.isPresent()) {
                  // The tool-call ids it opens or answers (#871), so author erasure binds each
                  // result to its call.
                  var ids = toolCallIds(event.getMessage());
                  memory.append(
                      owner,
                      scope,
                      message.get(),
                      ids.isEmpty() ? Map.of() : Map.of(TOOL_CALL_IDS, encode(ids)));
                  appended.add(message.get());
                }
              }
              if (!decided.isEmpty() || ledger.epoch() != epoch) {
                repository.recordLedger(session.id(), decided, epoch);
              }
              return null;
            });
    return appended;
  }

  /** Whether the segment was erased since the ledger was written, or since the session began. */
  private boolean erasedSince(
      Session session, MemoryScope scope, MemorySessionRepository.Ledger ledger, long epoch) {
    if (ledger.epoch() >= 0) {
      return ledger.epoch() < epoch;
    }
    if (epoch == 0) {
      return false;
    }
    var segment = scope.segment();
    return memory.engine().erasureLedger().entries().stream()
        .filter(certificate -> certificate.segment().segment().equals(segment))
        .map(ErasureCertificate::erasedAt)
        .anyMatch(erasedAt -> !session.createdAt().isAfter(erasedAt));
  }

  /** The ids of the turns working memory holds for the session now, failed and hidden included. */
  private Set<String> heldIds(MemoryScope scope, Instant now) {
    return memory
        .sessions()
        .get(scope, now)
        .map(
            session ->
                session.messages().stream()
                    .map(MemoryMessage::id)
                    .filter(Objects::nonNull)
                    .collect(Collectors.toCollection(HashSet::new)))
        .orElseGet(HashSet::new);
  }

  /** Ids of events, for a ledger written in bulk. */
  static Set<String> ids(Collection<SessionEvent> events) {
    return events.stream().map(SessionEvent::getId).collect(Collectors.toUnmodifiableSet());
  }

  /**
   * The working-memory turn for a message event, its id the event's; empty when it says nothing.
   */
  static Optional<MemoryMessage> toMemoryMessage(SessionEvent event) {
    var message = event.getMessage();
    var role =
        switch (message.getMessageType()) {
          case USER -> MemoryMessage.Role.USER;
          case ASSISTANT -> MemoryMessage.Role.ASSISTANT;
          case SYSTEM -> MemoryMessage.Role.SYSTEM;
          case TOOL -> MemoryMessage.Role.TOOL;
        };
    var content = render(message);
    if (content.isBlank()) {
      return Optional.empty();
    }
    return Optional.of(MemoryMessage.of(role, content, event.getTimestamp()).withId(event.getId()));
  }

  private static String render(Message message) {
    if (message instanceof ToolResponseMessage results) {
      return results.getResponses().stream()
          .map(response -> "tool result " + response.name() + ": " + response.responseData())
          .collect(Collectors.joining("\n"));
    }
    var text = message.getText() == null ? "" : message.getText().strip();
    if (message instanceof AssistantMessage assistant && assistant.hasToolCalls()) {
      var calls =
          assistant.getToolCalls().stream()
              .map(call -> "tool call " + call.name() + " " + call.arguments())
              .collect(Collectors.joining("\n"));
      return text.isEmpty() ? calls : text + "\n" + calls;
    }
    return text;
  }
}
