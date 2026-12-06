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

import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.core.WorkingMemorySessions;
import java.time.Clock;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.session.Session;
import org.springframework.ai.session.SessionEvent;
import org.springframework.ai.session.compaction.CompactionRequest;
import org.springframework.ai.session.compaction.CompactionResult;
import org.springframework.ai.session.compaction.CompactionStrategy;

/**
 * Wraps the application's {@link CompactionStrategy} so that what a compaction drops from the view
 * is forwarded into working memory first (#445, promoted from the #43 test fixture).
 *
 * <p>Spring AI's {@code WindowCompactionStrategy} moves the view forward and may summarize what it
 * drops, so the detail of the dropped turns is lost to the model. This wrapper delegates to the
 * real strategy and, when the decision covers events, appends each covered message event to the
 * session's working memory, where consolidation (extraction and promotion) can reach it: compaction
 * becomes input to long-term memory rather than a loss. The delegate's decision is returned
 * unchanged.
 *
 * <ul>
 *   <li><b>What is forwarded.</b> Every covered event that carries a message: user and assistant
 *       messages as said, an assistant's tool calls as {@code tool call <name> <arguments>}, tool
 *       results as {@code tool result <name>: <data>} under {@link MemoryMessage.Role#TOOL}, and
 *       system messages. Synthetic events (a summary an earlier compaction wrote, and its shadow
 *       prompt) are not: they restate turns that were themselves forwarded.
 *   <li><b>Provenance.</b> The working-memory session is the Spring AI session ({@link
 *       SessionScopes}), and each forwarded turn's id is its event's id, so a memory promoted from
 *       it names, in {@code WorkingMemorySessions.SOURCE_TURNS}, the events it came from.
 *   <li><b>At most once.</b> A turn whose id the working-memory session already holds is not
 *       appended again, so a compaction decided twice over the same view (Spring AI decides again
 *       when a concurrent append overtook its write) forwards each event once. The check and the
 *       appends run under the session's lock.
 * </ul>
 *
 * <p>The forward happens when the strategy decides, before Spring AI records the decision; if the
 * record is then given up, the events stay in the view and in working memory, and the next
 * compaction finds them held.
 */
public final class ForwardingCompactionStrategy implements CompactionStrategy {

  private final CompactionStrategy delegate;
  private final WorkingMemorySessions sessions;
  private final Function<Session, MemoryScope> scopes;
  private final Clock clock;

  private ForwardingCompactionStrategy(Builder builder) {
    this.delegate = Objects.requireNonNull(builder.delegate, "delegate");
    this.sessions = Objects.requireNonNull(builder.sessions, "sessions");
    this.scopes = Objects.requireNonNull(builder.scopes, "scopes");
    this.clock = Objects.requireNonNull(builder.clock, "clock");
  }

  public static Builder builder() {
    return new Builder();
  }

  @Override
  public CompactionResult compact(CompactionRequest request) {
    var result = delegate.compact(request);
    if (!result.isUnchanged()) {
      forward(request.session(), result.coveredEvents());
    }
    return result;
  }

  /** Appends the events' messages to the session's working memory, each event at most once. */
  private void forward(Session session, List<SessionEvent> events) {
    var scope = scopes.apply(session);
    sessions.serialized(
        scope,
        () -> {
          var now = clock.instant();
          var held =
              sessions
                  .get(scope, now)
                  .map(
                      memory ->
                          memory.messages().stream()
                              .map(MemoryMessage::id)
                              .filter(Objects::nonNull)
                              .collect(Collectors.toCollection(HashSet::new)))
                  .orElseGet(HashSet::new);
          for (var event : events) {
            if (!event.hasMessage() || event.isSynthetic() || !held.add(event.getId())) {
              continue;
            }
            var message = toMemoryMessage(event);
            if (message.isPresent()) {
              sessions.append(scope, message.get(), now);
            }
          }
          return null;
        });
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

  /** Assembly; the delegate, the working-memory sessions and the scope resolution are required. */
  public static final class Builder {
    private CompactionStrategy delegate;
    private WorkingMemorySessions sessions;
    private Function<Session, MemoryScope> scopes;
    private Clock clock = Clock.systemUTC();

    private Builder() {}

    /** The strategy that decides the compaction; its decision is returned unchanged. */
    public Builder delegate(CompactionStrategy delegate) {
      this.delegate = delegate;
      return this;
    }

    /** The working memory the covered events are forwarded to. */
    public Builder sessions(WorkingMemorySessions sessions) {
      this.sessions = sessions;
      return this;
    }

    /**
     * Which working-memory session a Spring AI session's events go to; see {@link SessionScopes}.
     */
    public Builder scopes(Function<Session, MemoryScope> scopes) {
      this.scopes = scopes;
      return this;
    }

    public Builder clock(Clock clock) {
      this.clock = clock;
      return this;
    }

    public ForwardingCompactionStrategy build() {
      return new ForwardingCompactionStrategy(this);
    }
  }
}
