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

import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.spring.ai.ConversationCaptureAdvisor;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.ai.model.session.autoconfigure.SessionServiceDecorator;
import org.springframework.ai.session.CreateSessionRequest;
import org.springframework.ai.session.EventFilter;
import org.springframework.ai.session.EventQuery;
import org.springframework.ai.session.Session;
import org.springframework.ai.session.SessionEvent;
import org.springframework.ai.session.SessionService;
import org.springframework.ai.session.compaction.CompactionResult;
import org.springframework.ai.session.compaction.CompactionStrategy;
import org.springframework.ai.session.compaction.CompactionTrigger;

/**
 * Captures a conversation into working memory from Spring AI Session's event log rather than the
 * advisor chain (#446), so the turns the log already holds are not recorded a second time.
 *
 * <p>As a {@link SessionServiceDecorator}, Spring AI's {@code SessionServiceAutoConfiguration}
 * wraps the {@code SessionService} it builds with it. Every message event the service appends (user
 * and assistant messages, tool calls, tool results) is then appended to the session's working
 * memory, once the append succeeded, with the event id as the turn id: a batch whose version no
 * longer matched writes nothing and captures nothing, a synthetic summary is not a turn, and an
 * event the working memory already holds (forwarded by a compaction, #445) is not appended again.
 * Events of other types, memory's own {@link SessionMemoryEvents} among them, are not turns.
 *
 * <p>As a {@link ConversationCaptureAdvisor.CapturedElsewhere}, it tells the capture advisor to
 * leave every call that names a conversation, the session id Spring AI's session advisors read from
 * the same context key, once it decorates a service: one path captures a call, never both. A call
 * that names no conversation is not a session call, and the advisor captures it as before. An
 * application that builds its own {@code SessionService} is not decorated, so its calls stay with
 * the advisor.
 */
public final class SessionEventCapture
    implements SessionServiceDecorator, ConversationCaptureAdvisor.CapturedElsewhere {

  private final WorkingMemoryTurns turns;
  private final Clock clock;
  private final AtomicBoolean decorating = new AtomicBoolean();

  public SessionEventCapture(
      Memory memory, MemorySessionRepository repository, String defaultSubject, Clock clock) {
    this.turns = new WorkingMemoryTurns(memory, repository, defaultSubject);
    this.clock = Objects.requireNonNull(clock, "clock");
  }

  @Override
  public SessionService decorate(SessionService sessionService) {
    decorating.set(true);
    return new Capturing(Objects.requireNonNull(sessionService, "sessionService"));
  }

  @Override
  public boolean test(Map<String, Object> context) {
    return decorating.get() && context.get(ConversationCaptureAdvisor.CONVERSATION_ID) != null;
  }

  private void capture(SessionService service, String sessionId, List<SessionEvent> events) {
    if (events.stream().noneMatch(SessionEvent::hasMessage)) {
      return;
    }
    var session = service.findById(sessionId);
    if (session == null) {
      return;
    }
    turns.append(session, events, WorkingMemoryTurns.ids(events));
  }

  /** The decorated service: every call delegates; successful appends are captured after. */
  private final class Capturing implements SessionService {
    private final SessionService delegate;

    Capturing(SessionService delegate) {
      this.delegate = delegate;
    }

    @Override
    public Session create(CreateSessionRequest request) {
      return delegate.create(request);
    }

    @Override
    public Session findById(String sessionId) {
      return delegate.findById(sessionId);
    }

    @Override
    public List<Session> findByMetadata(String name, String value) {
      return delegate.findByMetadata(name, value);
    }

    @Override
    public void delete(String sessionId) {
      delegate.delete(sessionId);
    }

    @Override
    public int deleteExpiredSessions(Instant before) {
      return delegate.deleteExpiredSessions(before);
    }

    @Override
    public void appendEvent(SessionEvent event) {
      delegate.appendEvent(event);
      capture(delegate, event.getSessionId(), List.of(event));
    }

    @Override
    public boolean appendEvents(String sessionId, List<SessionEvent> events, long expectedVersion) {
      var appended = delegate.appendEvents(sessionId, events, expectedVersion);
      if (appended) {
        capture(delegate, sessionId, events);
      }
      return appended;
    }

    @Override
    public long getEventVersion(String sessionId) {
      return delegate.getEventVersion(sessionId);
    }

    @Override
    public List<SessionEvent> getEvents(String sessionId, EventFilter filter) {
      return delegate.getEvents(sessionId, filter);
    }

    @Override
    public List<SessionEvent> searchEvents(String sessionId, EventQuery query) {
      return delegate.searchEvents(sessionId, query);
    }

    @Override
    public CompactionResult compact(
        String sessionId, CompactionTrigger trigger, CompactionStrategy strategy) {
      return delegate.compact(sessionId, trigger, strategy);
    }
  }
}
