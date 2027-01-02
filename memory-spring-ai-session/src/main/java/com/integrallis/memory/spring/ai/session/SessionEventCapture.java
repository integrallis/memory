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
import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.spring.ai.ConversationCaptureAdvisor;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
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
 * memory, once the append succeeded, through {@link WorkingMemoryTurns}: as the session's owner
 * through the facade's write checks, each event at most once ever (a ledger kept with the session),
 * and nothing from before an erasure. A batch whose version no longer matched writes nothing and
 * captures nothing. A capture that fails (a refused write, a store that cannot write) is logged and
 * counted ({@link #captureFailures}), and never fails the append: the event is in the log, and the
 * chat call goes on.
 *
 * <p>As a {@link ConversationCaptureAdvisor.CapturedElsewhere}, it hands a call off from the
 * capture advisor only when that call actually goes through it (#446 review): the advisor defers a
 * call whose chain still holds Spring AI's {@code SessionTurnAdvisor}, and records it itself unless
 * this capture wrote the call's user turn for that conversation after the call began. A client that
 * uses only the capture advisor, or session advisors on a service this does not decorate, is
 * captured by the advisor. On a failed model call the user turn captured from the log is marked
 * failed (#296).
 *
 * <p>A returned call is matched by the id Spring AI's session advisors store its message under,
 * which they put in the call's context; a chain that carries no such id (a {@code
 * SessionTurnAdvisor} without {@code SessionMemoryAdvisor}) and a failed call fall back to the
 * conversation's latest capture since the call began, so two such calls on one conversation at once
 * can still be told apart wrongly. What is remembered for the hand-off leaves with the session: on
 * its delete, its expiry and its erasure ({@link MemorySessionRepository#onRemoved}).
 */
public final class SessionEventCapture
    implements SessionServiceDecorator, ConversationCaptureAdvisor.CapturedElsewhere {

  /** Spring AI's advisor that writes a session call's turns into the session's log. */
  static final String SESSION_TURN_ADVISOR =
      "org.springframework.ai.session.advisor.SessionTurnAdvisor";

  private static final System.Logger LOG = System.getLogger(SessionEventCapture.class.getName());

  private final WorkingMemoryTurns turns;
  private final Clock clock;
  private final AtomicLong failures = new AtomicLong();

  /** The context key Spring AI's session advisors name a call's stored user message under. */
  static final String REQUEST_EVENT_ID = "chat_memory_request_event_id";

  /** How many captured user turns are remembered by event id for the hand-off. */
  private static final int REMEMBERED = 10_000;

  /**
   * The user turns captured, by event id: what a deferred call whose context names its stored
   * message asks about, so it is claimed by its own turn only. Bounded; pruned with the session.
   */
  private final Map<String, Latest> byEvent =
      java.util.Collections.synchronizedMap(
          new java.util.LinkedHashMap<>(16, 0.75f, true) {
            private static final long serialVersionUID = 1L;

            @Override
            protected boolean removeEldestEntry(Map.Entry<String, Latest> eldest) {
              return size() > REMEMBERED;
            }
          });

  /**
   * The latest user turn captured per session, and when: what a failed deferred call, whose context
   * names no stored message, asks about. Pruned with the session.
   */
  private final Map<String, Latest> latest = new ConcurrentHashMap<>();

  private record Latest(String sessionId, MemoryScope scope, MemoryMessage turn, Instant at) {}

  public SessionEventCapture(
      Memory memory, MemorySessionRepository repository, String defaultSubject, Clock clock) {
    this.turns = new WorkingMemoryTurns(memory, repository, defaultSubject);
    this.clock = Objects.requireNonNull(clock, "clock");
    // A session the repository removes (deleted, expired, erased) takes what was remembered of its
    // turns with it (third review).
    repository.onRemoved(removed -> prune(removed::equals));
  }

  @Override
  public SessionService decorate(SessionService sessionService) {
    return new Capturing(Objects.requireNonNull(sessionService, "sessionService"));
  }

  @Override
  public boolean mayCapture(Map<String, Object> context, List<String> advisorsAhead) {
    return context.get(ConversationCaptureAdvisor.CONVERSATION_ID) != null
        && advisorsAhead.contains(SESSION_TURN_ADVISOR);
  }

  @Override
  public Optional<Captured> captured(Map<String, Object> context, Instant since) {
    var id = context.get(ConversationCaptureAdvisor.CONVERSATION_ID);
    if (id == null) {
      return Optional.empty();
    }
    // A returned call's context names the event its user message was stored under: claimed only
    // by the capture of that event, never by another call's on the same conversation.
    if (context.get(REQUEST_EVENT_ID) instanceof String eventId) {
      var own = byEvent.remove(eventId);
      return own == null ? Optional.empty() : Optional.of(new Captured(own.scope(), own.turn()));
    }
    var found = latest.get(id.toString());
    if (found == null || found.at().isBefore(since)) {
      return Optional.empty();
    }
    return Optional.of(new Captured(found.scope(), found.turn()));
  }

  /** How many captured turns the hand-off remembers now; for tests and monitoring. */
  public int remembered() {
    return byEvent.size() + latest.size();
  }

  /** Forgets what the hand-off remembers for sessions {@code gone} says no longer exist. */
  private void prune(java.util.function.Predicate<String> gone) {
    latest.keySet().removeIf(gone);
    synchronized (byEvent) {
      byEvent.values().removeIf(entry -> gone.test(entry.sessionId()));
    }
  }

  /** How many captures failed since this started; each was logged, none failed an append. */
  public long captureFailures() {
    return failures.get();
  }

  private void capture(SessionService service, String sessionId, List<SessionEvent> events) {
    if (events.stream().noneMatch(SessionEvent::hasMessage)) {
      return;
    }
    try {
      var session = service.findById(sessionId);
      if (session == null) {
        return;
      }
      var appended = turns.append(session, events, WorkingMemoryTurns.ids(events));
      var scope = turns.scopeOf(session);
      for (var turn : appended) {
        if (turn.role() == MemoryMessage.Role.USER) {
          var entry = new Latest(sessionId, scope, turn, clock.instant());
          latest.put(sessionId, entry);
          byEvent.put(turn.id(), entry);
        }
      }
    } catch (RuntimeException failure) {
      failures.incrementAndGet();
      LOG.log(
          System.Logger.Level.WARNING,
          "A turn of session " + sessionId + " could not be captured into working memory",
          failure);
    }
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
      prune(sessionId::equals);
    }

    @Override
    public int deleteExpiredSessions(Instant before) {
      var deleted = delegate.deleteExpiredSessions(before);
      if (deleted > 0) {
        // For a delegate whose repository does not report removals: look the sessions up first,
        // never while holding the hand-off's monitor.
        var gone = new java.util.HashSet<String>();
        for (var id : java.util.List.copyOf(latest.keySet())) {
          if (delegate.findById(id) == null) {
            gone.add(id);
          }
        }
        prune(gone::contains);
      }
      return deleted;
    }

    @Override
    public void appendEvent(SessionEvent event) {
      // No lock is held while the delegate runs (#872 follow-up): its work inside an append (Spring
      // AI summarising a compaction with a model) never holds up an erasure, and it may append to
      // another session. The log write itself takes the session's lock, and capture refuses an
      // event erased or written before an erasure, so an erasure between the two leaves nothing.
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
