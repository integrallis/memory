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

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * The session-scoped area where a conversation lives before anything becomes long-term memory.
 *
 * <p>Holds the message transcript, a rolling summary slot, arbitrary session data, and a staging
 * area of candidate {@link MemoryRecord}s awaiting promotion. Bound to a session by construction:
 * working memory without a session identifier has nothing to be working on.
 *
 * <p>Expiry is measured from last activity, not creation — a session in active use never expires
 * under its participants.
 *
 * @param scope where this session lives; the session id is required
 * @param messages the transcript, in order
 * @param summary the rolling conversation summary, empty until one is produced
 * @param staged candidate memories awaiting promotion, all within this scope's segment
 * @param data arbitrary session state
 * @param maxTokens the transcript budget beyond which summarization is signalled
 * @param ttl how long the session survives inactivity
 * @param createdAt when the session began
 * @param lastAccessedAt the activity instant expiry is measured from
 */
public record WorkingMemory(
    MemoryScope scope,
    List<MemoryMessage> messages,
    Optional<String> summary,
    List<MemoryRecord> staged,
    Map<String, String> data,
    int maxTokens,
    Duration ttl,
    Instant createdAt,
    Instant lastAccessedAt) {

  /** The transcript budget a fresh session starts with. */
  public static final int DEFAULT_MAX_TOKENS = 8000;

  /** How long a fresh session survives inactivity. */
  public static final Duration DEFAULT_TTL = Duration.ofHours(1);

  public WorkingMemory {
    Objects.requireNonNull(scope, "scope");
    if (scope.sessionId().isEmpty()) {
      throw new IllegalArgumentException("working memory requires a session id on its scope");
    }
    messages = List.copyOf(messages);
    staged = List.copyOf(staged);
    data = Map.copyOf(data);
    Objects.requireNonNull(summary, "summary");
    Objects.requireNonNull(ttl, "ttl");
    Objects.requireNonNull(createdAt, "createdAt");
    Objects.requireNonNull(lastAccessedAt, "lastAccessedAt");
    if (maxTokens < 1) {
      throw new IllegalArgumentException("maxTokens must be positive: " + maxTokens);
    }
    for (var record : staged) {
      if (!record.scope().sameSegment(scope)) {
        throw new IllegalArgumentException(
            "staged memory " + record.id() + " belongs to another segment");
      }
    }
  }

  /** A fresh, empty session at {@code at}. */
  public static WorkingMemory create(MemoryScope scope, Instant at) {
    return new WorkingMemory(
        scope,
        List.of(),
        Optional.empty(),
        List.of(),
        Map.of(),
        DEFAULT_MAX_TOKENS,
        DEFAULT_TTL,
        at,
        at);
  }

  public WorkingMemory append(MemoryMessage message) {
    var next = new ArrayList<>(messages);
    next.add(Objects.requireNonNull(message, "message"));
    return new WorkingMemory(
        scope, next, summary, staged, data, maxTokens, ttl, createdAt, lastAccessedAt);
  }

  /** Stages a candidate for later promotion; the transcript is untouched. */
  public WorkingMemory stage(MemoryRecord record) {
    var next = new ArrayList<>(staged);
    next.add(Objects.requireNonNull(record, "record"));
    return new WorkingMemory(
        scope, messages, summary, next, data, maxTokens, ttl, createdAt, lastAccessedAt);
  }

  public WorkingMemory withSummary(String newSummary) {
    return new WorkingMemory(
        scope,
        messages,
        Optional.of(newSummary),
        staged,
        data,
        maxTokens,
        ttl,
        createdAt,
        lastAccessedAt);
  }

  public WorkingMemory withData(String key, String value) {
    var next = new LinkedHashMap<>(data);
    next.put(Objects.requireNonNull(key, "key"), Objects.requireNonNull(value, "value"));
    return new WorkingMemory(
        scope, messages, summary, staged, next, maxTokens, ttl, createdAt, lastAccessedAt);
  }

  /** The staging area emptied, after a promotion that clears. */
  public WorkingMemory withoutStaged() {
    return new WorkingMemory(
        scope, messages, summary, List.of(), data, maxTokens, ttl, createdAt, lastAccessedAt);
  }

  /** Every currently-unconsumed message marked as consumed by extraction at {@code at}. */
  public WorkingMemory withMessagesPersisted(Instant at) {
    var next =
        messages.stream()
            .map(message -> message.isPersisted() ? message : message.markPersisted(at))
            .toList();
    return new WorkingMemory(
        scope, next, summary, staged, data, maxTokens, ttl, createdAt, lastAccessedAt);
  }

  /** Activity at {@code at}; expiry is measured from here. */
  public WorkingMemory touched(Instant at) {
    return new WorkingMemory(scope, messages, summary, staged, data, maxTokens, ttl, createdAt, at);
  }

  public boolean isExpiredAt(Instant at) {
    return lastAccessedAt.plus(ttl).isBefore(at);
  }

  public List<MemoryMessage> unpersistedMessages() {
    return messages.stream().filter(message -> !message.isPersisted()).toList();
  }

  /**
   * A rough transcript size in tokens, at the conventional four characters per token.
   *
   * <p>A heuristic on purpose: the budget decides when to summarize, not what fits a model context,
   * and a tokenizer dependency here would buy precision nothing downstream uses.
   */
  public int tokenEstimate() {
    var chars = 0L;
    for (var message : messages) {
      chars += message.content().length();
    }
    return (int) Math.min(Integer.MAX_VALUE, (chars + 3) / 4);
  }

  public boolean needsSummarization() {
    return tokenEstimate() > maxTokens;
  }
}
