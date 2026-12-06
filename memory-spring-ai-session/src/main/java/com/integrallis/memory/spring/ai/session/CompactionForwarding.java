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
import java.util.Objects;
import org.springframework.ai.session.compaction.CompactionStrategy;

/**
 * Wraps compaction strategies so that what they drop reaches working memory (#445): the bean an
 * application uses where it configures compaction, for example {@code
 * SessionAdvisors.builder(service).compaction(trigger, forwarding.wrap(strategy))}. Every wrapped
 * strategy forwards into the same memory, ledger and scope resolution; see {@link
 * ForwardingCompactionStrategy}.
 */
public final class CompactionForwarding {

  private final Memory memory;
  private final MemorySessionRepository repository;
  private final String defaultSubject;

  public CompactionForwarding(
      Memory memory, MemorySessionRepository repository, String defaultSubject) {
    this.memory = Objects.requireNonNull(memory, "memory");
    this.repository = Objects.requireNonNull(repository, "repository");
    this.defaultSubject = Objects.requireNonNull(defaultSubject, "defaultSubject");
  }

  /** {@code strategy}, forwarding what it covers into working memory before it is recorded. */
  public ForwardingCompactionStrategy wrap(CompactionStrategy strategy) {
    return ForwardingCompactionStrategy.builder()
        .delegate(Objects.requireNonNull(strategy, "strategy"))
        .memory(memory)
        .repository(repository)
        .defaultSubject(defaultSubject)
        .build();
  }
}
