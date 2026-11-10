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
 * @param id the turn's id in its session (#349), null until a session holds the turn: assigned when
 *     the turn is appended ({@link WorkingMemory} assigns it), unique in the session and stable
 *     from then on. Everything kept about a turn (its hidden mark, a framework's data for it, what
 *     extraction staged from it) is keyed on it. It is not part of {@link #equals}: two messages
 *     saying the same thing at the same time are equal, and {@link #isSameTurnAs} tells turns
 *     apart.
 */
public record MemoryMessage(
    Role role,
    String content,
    Instant createdAt,
    Optional<Instant> persistedAt,
    boolean failed,
    String id) {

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
    this(role, content, createdAt, persistedAt, false, null);
  }

  /** A turn with no id yet: the shape every message had before #349. */
  public MemoryMessage(
      Role role, String content, Instant createdAt, Optional<Instant> persistedAt, boolean failed) {
    this(role, content, createdAt, persistedAt, failed, null);
  }

  /** The same message with {@code newId} as its turn id. */
  public MemoryMessage withId(String newId) {
    return new MemoryMessage(role, content, createdAt, persistedAt, failed, newId);
  }

  /** The id everything kept about this turn is keyed on: its id, or its time before it has one. */
  public String turnId() {
    return id != null ? id : createdAt.toString();
  }

  /** Equal role, words, time, extraction mark and failure mark; the id is not compared. */
  @Override
  public boolean equals(Object other) {
    return other instanceof MemoryMessage that
        && role == that.role
        && failed == that.failed
        && content.equals(that.content)
        && createdAt.equals(that.createdAt)
        && persistedAt.equals(that.persistedAt);
  }

  @Override
  public int hashCode() {
    return Objects.hash(role, content, createdAt, persistedAt, failed);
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
    return new MemoryMessage(role, content, createdAt, Optional.of(at), failed, id);
  }

  /** The same message, marked as a turn whose model call failed (#296). */
  public MemoryMessage markFailed() {
    return new MemoryMessage(role, content, createdAt, persistedAt, true, id);
  }

  public boolean isPersisted() {
    return persistedAt.isPresent();
  }

  /** Whether this turn's model call failed: see the class documentation. */
  public boolean isFailed() {
    return failed;
  }

  /**
   * Whether {@code other} is the same spoken turn, whatever extraction or a failure has since
   * recorded about it: the same id when both have one (#349), else the same role, words and time.
   */
  public boolean isSameTurnAs(MemoryMessage other) {
    if (id != null && other.id != null) {
      return id.equals(other.id) && role == other.role;
    }
    return role == other.role && content.equals(other.content) && createdAt.equals(other.createdAt);
  }
}
