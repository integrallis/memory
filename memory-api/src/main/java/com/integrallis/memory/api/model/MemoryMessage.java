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
package com.integrallis.memory.api.model;

import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/**
 * One turn of a conversation held in working memory.
 *
 * <p>{@code persistedAt} records whether extraction has already consumed this turn, so a repeated
 * extraction pass does not mint the same memories twice. Empty means not yet processed.
 *
 * <p>{@code failed} marks a user turn whose model call failed (#296): the question was asked and
 * never answered. A failed turn stays in the session's transcript so the failure can be seen, and
 * is left out of everything that treats the transcript as conversation: extraction, compaction's
 * summary, dreaming, and every surface that hands earlier turns back to a model ({@link
 * WorkingMemory#contextMessages()}). The framework adapters write it this way; a LangChain4j
 * per-event capture also marks a turn whose invocation is still running, until it completes.
 *
 * @param role who spoke
 * @param content what was said
 * @param createdAt when it was said
 * @param persistedAt when extraction consumed it, empty until it has
 * @param failed whether this turn's model call failed, leaving it unanswered
 */
public record MemoryMessage(
    Role role, String content, Instant createdAt, Optional<Instant> persistedAt, boolean failed) {

  /** Who produced a message. */
  public enum Role {
    USER,
    ASSISTANT,
    SYSTEM,
    TOOL
  }

  public MemoryMessage {
    Objects.requireNonNull(role, "role");
    Objects.requireNonNull(content, "content");
    Objects.requireNonNull(createdAt, "createdAt");
    Objects.requireNonNull(persistedAt, "persistedAt");
  }

  /** A turn that has not failed: the shape every message had before #296. */
  public MemoryMessage(
      Role role, String content, Instant createdAt, Optional<Instant> persistedAt) {
    this(role, content, createdAt, persistedAt, false);
  }

  public static MemoryMessage user(String content, Instant at) {
    return new MemoryMessage(Role.USER, content, at, Optional.empty());
  }

  public static MemoryMessage assistant(String content, Instant at) {
    return new MemoryMessage(Role.ASSISTANT, content, at, Optional.empty());
  }

  public static MemoryMessage of(Role role, String content, Instant at) {
    return new MemoryMessage(role, content, at, Optional.empty());
  }

  /** The same message, marked as consumed by extraction at {@code at}. */
  public MemoryMessage markPersisted(Instant at) {
    return new MemoryMessage(role, content, createdAt, Optional.of(at), failed);
  }

  /** The same message, marked as a turn whose model call failed (#296). */
  public MemoryMessage markFailed() {
    return new MemoryMessage(role, content, createdAt, persistedAt, true);
  }

  public boolean isPersisted() {
    return persistedAt.isPresent();
  }

  /** Whether this turn's model call failed: see the class documentation. */
  public boolean isFailed() {
    return failed;
  }

  /**
   * Whether {@code other} is the same spoken turn: the same role, words and time, whatever
   * extraction or a failure has since recorded about it.
   */
  public boolean isSameTurnAs(MemoryMessage other) {
    return role == other.role && content.equals(other.content) && createdAt.equals(other.createdAt);
  }
}
