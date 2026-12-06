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
import java.util.Objects;
import java.util.function.Function;
import org.springframework.ai.session.Session;

/**
 * Which working-memory session a Spring AI session's turns belong to: the one place the session
 * paths of this module (compaction forwarding, capture from the event log) decide it, so they
 * always agree.
 */
public final class SessionScopes {

  private SessionScopes() {}

  /**
   * The session's owner, the user {@code SessionAttributes.PRINCIPAL_NAME} names, in the
   * repository's tenant, narrowed to the Spring AI session's id ({@link
   * MemorySessionRepository#scopeOf}); a session that names no principal belongs to {@code
   * defaultSubject} in that tenant.
   */
  public static Function<Session, MemoryScope> principalOr(
      MemorySessionRepository repository, String defaultSubject) {
    Objects.requireNonNull(repository, "repository");
    Objects.requireNonNull(defaultSubject, "defaultSubject");
    var fallback = MemoryScope.of(repository.tenant(), defaultSubject);
    return session ->
        repository.scopeOf(session).orElseGet(() -> fallback.withSession(session.id()));
  }
}
