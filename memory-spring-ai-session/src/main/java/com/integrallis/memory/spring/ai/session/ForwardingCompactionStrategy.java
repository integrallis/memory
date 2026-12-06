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
import java.util.Set;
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
 *       results as {@code tool result <name>: <data>} under the tool role, and system messages.
 *       Synthetic events (a summary an earlier compaction wrote, and its shadow prompt) are not.
 *   <li><b>Provenance.</b> The working-memory session is the Spring AI session ({@link
 *       SessionScopes}), and each forwarded turn's id is its event's id, so a memory promoted from
 *       it names, in {@code WorkingMemorySessions.SOURCE_TURNS}, the events it came from.
 *   <li><b>At most once, ever, and nothing erased or forgotten</b> (#445 review). A persistent
 *       ledger kept with the session records every event taken; an event in it is never forwarded
 *       again, whatever working memory holds now, so a cleared session, a fold, an expiry or a
 *       forgotten turn does not bring a turn back. Nothing the log held before an erasure of the
 *       segment is forwarded. See {@link WorkingMemoryTurns}.
 *   <li><b>Checked.</b> Turns are written through the facade, as the session's owner.
 * </ul>
 *
 * <p>The forward happens when the strategy decides, before Spring AI records the decision; if the
 * record is then given up, the events are in the ledger, and the next compaction does not forward
 * them again.
 */
public final class ForwardingCompactionStrategy implements CompactionStrategy {

  private final CompactionStrategy delegate;
  private final WorkingMemoryTurns turns;

  private ForwardingCompactionStrategy(Builder builder) {
    this.delegate = Objects.requireNonNull(builder.delegate, "delegate");
    this.turns =
        new WorkingMemoryTurns(
            Objects.requireNonNull(builder.memory, "memory"),
            Objects.requireNonNull(builder.repository, "repository"),
            Objects.requireNonNull(builder.defaultSubject, "defaultSubject"));
  }

  public static Builder builder() {
    return new Builder();
  }

  @Override
  public CompactionResult compact(CompactionRequest request) {
    var result = delegate.compact(request);
    if (!result.isUnchanged()) {
      turns.append(request.session(), result.coveredEvents(), Set.of());
    }
    return result;
  }

  /** Assembly; every part is required. */
  public static final class Builder {
    private CompactionStrategy delegate;
    private Memory memory;
    private MemorySessionRepository repository;
    private String defaultSubject;

    private Builder() {}

    /** The strategy that decides the compaction; its decision is returned unchanged. */
    public Builder delegate(CompactionStrategy delegate) {
      this.delegate = delegate;
      return this;
    }

    /** The memory whose working memory the covered events go to, through its write checks. */
    public Builder memory(Memory memory) {
      this.memory = memory;
      return this;
    }

    /** The session repository, which keeps the ledger of forwarded events beside each session. */
    public Builder repository(MemorySessionRepository repository) {
      this.repository = repository;
      return this;
    }

    /** The subject a session that names no principal belongs to; see {@link SessionScopes}. */
    public Builder defaultSubject(String defaultSubject) {
      this.defaultSubject = defaultSubject;
      return this;
    }

    public ForwardingCompactionStrategy build() {
      return new ForwardingCompactionStrategy(this);
    }
  }
}
