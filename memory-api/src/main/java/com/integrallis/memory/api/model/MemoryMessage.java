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
 * @param role who spoke
 * @param content what was said
 * @param createdAt when it was said
 * @param persistedAt when extraction consumed it, empty until it has
 */
public record MemoryMessage(
    Role role, String content, Instant createdAt, Optional<Instant> persistedAt) {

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
    return new MemoryMessage(role, content, createdAt, Optional.of(at));
  }

  public boolean isPersisted() {
    return persistedAt.isPresent();
  }
}
