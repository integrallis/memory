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

import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.PromotionResult;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.facade.Memory;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.Supplier;
import org.springframework.ai.session.Session;
import org.springframework.ai.session.SessionService;

/**
 * Promotes a Spring AI session's working memory into long-term memory and records what admission
 * did in the session's log, as a {@link SessionMemoryEvents#ADMIT} event (#446). The promotion runs
 * as the session's owner ({@link MemorySessionRepository#principalOf}), or the default subject when
 * the session names none, through {@link Memory#promote}, so it is checked as any promotion is.
 * Promotions run another way (dreaming, REST) are not logged here.
 */
public final class SessionPromotion {

  private final Memory memory;
  private final MemorySessionRepository repository;
  private final Function<Session, MemoryScope> scopes;
  private final String defaultSubject;
  private final Supplier<SessionService> service;

  public SessionPromotion(
      Memory memory,
      MemorySessionRepository repository,
      String defaultSubject,
      Supplier<SessionService> service) {
    this.memory = Objects.requireNonNull(memory, "memory");
    this.repository = Objects.requireNonNull(repository, "repository");
    this.defaultSubject = Objects.requireNonNull(defaultSubject, "defaultSubject");
    this.scopes = SessionScopes.principalOr(repository, defaultSubject);
    this.service = Objects.requireNonNull(service, "service");
  }

  /**
   * Promotes what the session's working memory has staged, and appends the {@code MEMORY.ADMIT}
   * event.
   *
   * @throws IllegalArgumentException when no such session exists
   */
  public PromotionResult promote(String sessionId) {
    var session = repository.findById(sessionId);
    if (session == null) {
      throw new IllegalArgumentException("Session not found: " + sessionId);
    }
    var scope = scopes.apply(session);
    var owner =
        repository
            .principalOf(session)
            .orElseGet(() -> Principal.user(defaultSubject, repository.tenant()));
    var result = memory.promote(owner, scope);
    var event = SessionMemoryEvents.admit(sessionId, scope, result);
    var sessions = service.get();
    if (sessions != null) {
      sessions.appendEvent(event);
    } else {
      repository.appendEvent(event);
    }
    return result;
  }
}
