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

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.spring.ai.ConversationCaptureAdvisor;
import com.integrallis.memory.spring.ai.MemoryRecallAdvisor;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;
import org.springframework.ai.session.SessionService;

/**
 * Writes what {@link MemoryRecallAdvisor} recalled for a session call into that session's log, as a
 * {@link SessionMemoryEvents#RECALL} event, once the call has returned (#446). A call that names no
 * conversation, or names one that is not a session, is not logged.
 */
public final class SessionRecallEvents implements MemoryRecallAdvisor.RecallListener {

  private final Supplier<SessionService> service;

  /**
   * @param service the session service, looked up when a call returns (it is built after the
   *     advisors), or null when there is none
   */
  public SessionRecallEvents(Supplier<SessionService> service) {
    this.service = Objects.requireNonNull(service, "service");
  }

  @Override
  public void recalled(
      Map<String, Object> context, MemoryScope scope, String query, List<MemoryRecord> injected) {
    var id = context.get(ConversationCaptureAdvisor.CONVERSATION_ID);
    var sessions = service.get();
    if (!(id instanceof String sessionId) || sessionId.isBlank() || sessions == null) {
      return;
    }
    if (sessions.findById(sessionId) == null) {
      return;
    }
    sessions.appendEvent(SessionMemoryEvents.recall(sessionId, scope, query, injected));
  }
}
