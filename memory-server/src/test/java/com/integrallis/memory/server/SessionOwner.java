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
package com.integrallis.memory.server;

import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;

/**
 * The principal that owns a session, for tests that append turns (#651): the facade appends only as
 * a principal, so the writer's trust can be recorded against the turn. The session's agent when it
 * names one, acting for the segment's user; otherwise the user.
 */
final class SessionOwner {

  private SessionOwner() {}

  static Principal of(MemoryScope session) {
    return session
        .agentId()
        .map(agent -> Principal.agent(agent, session.tenantId(), session.scopeId()))
        .orElseGet(() -> Principal.user(session.scopeId(), session.tenantId()));
  }
}
