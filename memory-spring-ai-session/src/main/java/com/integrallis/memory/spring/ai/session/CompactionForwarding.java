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
import com.integrallis.memory.core.WorkingMemorySessions;
import java.util.Objects;
import java.util.function.Function;
import org.springframework.ai.session.Session;
import org.springframework.ai.session.compaction.CompactionStrategy;

/**
 * Wraps compaction strategies so that what they drop reaches working memory (#445): the bean an
 * application uses where it configures compaction, for example {@code
 * SessionAdvisors.builder(service).compaction(trigger, forwarding.wrap(strategy))}. Every wrapped
 * strategy forwards into the same working memory under the same scope resolution; see {@link
 * ForwardingCompactionStrategy}.
 */
public final class CompactionForwarding {

  private final WorkingMemorySessions sessions;
  private final Function<Session, MemoryScope> scopes;

  public CompactionForwarding(
      WorkingMemorySessions sessions, Function<Session, MemoryScope> scopes) {
    this.sessions = Objects.requireNonNull(sessions, "sessions");
    this.scopes = Objects.requireNonNull(scopes, "scopes");
  }

  /** {@code strategy}, forwarding what it covers into working memory before it is recorded. */
  public ForwardingCompactionStrategy wrap(CompactionStrategy strategy) {
    return ForwardingCompactionStrategy.builder()
        .delegate(Objects.requireNonNull(strategy, "strategy"))
        .sessions(sessions)
        .scopes(scopes)
        .build();
  }
}
