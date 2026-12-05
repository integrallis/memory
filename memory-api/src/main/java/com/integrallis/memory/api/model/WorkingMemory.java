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
    var assigned = new java.util.LinkedHashMap<>(data);
    messages = List.copyOf(withTurnIds(messages, assigned));
    staged = List.copyOf(staged);
    data = Map.copyOf(assigned);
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

  /**
   * The messages, each with a turn id (#349): one already given is kept; a message without one gets
   * its time ({@code createdAt.toString()}), or its time and {@code #2}, {@code #3}, ... when
   * another turn of the session already has that id. Deterministic, so a session stored before
   * turns had ids reads back with the ids its time-keyed data already used; unique, so two turns
   * sharing a time never share a mark.
   */
  private static List<MemoryMessage> withTurnIds(List<MemoryMessage> messages) {
    return withTurnIds(messages, new java.util.HashMap<>());
  }

  /**
   * As {@link #withTurnIds(List)}, never reissuing an id the session retired (#349): a turn without
   * an id whose time is not after {@link #RETIRED_KEY} (the latest time of a turn compaction folded
   * or a saved window dropped) gets its time, {@code ~} and the session's next sequence number
   * ({@link #ID_SEQUENCE_KEY}, advanced in {@code data}), so a turn restored with an earlier turn's
   * time never takes that turn's id, its marks or what was extracted from it.
   */
  private static List<MemoryMessage> withTurnIds(
      List<MemoryMessage> messages, Map<String, String> data) {
    var copy = List.copyOf(messages);
    if (copy.stream().allMatch(message -> message.id() != null)) {
      return copy;
    }
    var retired = data.containsKey(RETIRED_KEY) ? Instant.parse(data.get(RETIRED_KEY)) : null;
    var sequence = Long.parseLong(data.getOrDefault(ID_SEQUENCE_KEY, "0"));
    var taken = new java.util.HashSet<String>();
    for (var message : copy) {
      if (message.id() != null) {
        taken.add(message.id());
      }
    }
    var out = new java.util.ArrayList<MemoryMessage>(copy.size());
    for (var message : copy) {
      if (message.id() != null) {
        out.add(message);
        continue;
      }
      var base = message.createdAt().toString();
      String id;
      if (retired != null && !message.createdAt().isAfter(retired)) {
        do {
          id = base + "~" + ++sequence;
        } while (taken.contains(id));
        data.put(ID_SEQUENCE_KEY, Long.toString(sequence));
      } else {
        id = base;
        for (var n = 2; taken.contains(id); n++) {
          id = base + "#" + n;
        }
      }
      taken.add(id);
      out.add(message.withId(id));
    }
    return List.copyOf(out);
  }

  /**
   * Session data: the latest time of a turn the session retired (folded by compaction, dropped by a
   * saved window), at or before which a new turn's id is drawn from {@link #ID_SEQUENCE_KEY}.
   */
  public static final String RETIRED_KEY = "wm.retiredThrough";

  /** Session data: the last sequence number given to a turn id (see {@link #RETIRED_KEY}). */
  public static final String ID_SEQUENCE_KEY = "wm.idSequence";

  /** This session with {@code turns} recorded as retired: their ids are never given again. */
  public WorkingMemory retiring(List<MemoryMessage> turns) {
    if (turns.isEmpty()) {
      return this;
    }
    var latest = data.containsKey(RETIRED_KEY) ? Instant.parse(data.get(RETIRED_KEY)) : null;
    for (var turn : turns) {
      if (latest == null || turn.createdAt().isAfter(latest)) {
        latest = turn.createdAt();
      }
    }
    return withData(RETIRED_KEY, latest.toString());
  }

  /**
   * Whether every turn's id is the one {@link #withTurnIds} would derive for the same turns without
   * ids: then a store need not keep the ids, since reading derives them again.
   */
  public static boolean turnIdsAreDerived(List<MemoryMessage> messages) {
    var stripped = messages.stream().map(message -> message.withId(null)).toList();
    var derived = withTurnIds(stripped);
    for (var i = 0; i < messages.size(); i++) {
      if (!derived.get(i).id().equals(messages.get(i).turnId())) {
        return false;
      }
    }
    return true;
  }

  /** The session-data key that marks {@code message} hidden ({@link #HIDDEN_PREFIX}). */
  public static String hiddenKey(MemoryMessage message) {
    return HIDDEN_PREFIX + message.turnId();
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

  /**
   * The same session with {@code newMessages} as its transcript: the summary, staging area, data,
   * budget and lifetime are kept. The shape of a framework's history-window save, which hands back
   * the whole window after evicting from it.
   */
  public WorkingMemory withMessages(List<MemoryMessage> newMessages) {
    return new WorkingMemory(
        scope,
        Objects.requireNonNull(newMessages, "newMessages"),
        summary,
        staged,
        data,
        maxTokens,
        ttl,
        createdAt,
        lastAccessedAt);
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

  /** The same session with a different transcript budget — deployments and tests tune this. */
  public WorkingMemory withMaxTokens(int newMaxTokens) {
    return new WorkingMemory(
        scope, messages, summary, staged, data, newMaxTokens, ttl, createdAt, lastAccessedAt);
  }

  /**
   * The transcript compacted: {@code folded} oldest messages replaced by {@code newSummary}, which
   * supersedes whatever summary was there (it was written from those same messages).
   *
   * <p>The engine, not this record, decides what may be folded — the rule is that only messages
   * extraction has already consumed can be, because an unconsumed turn has not yet had its chance
   * to become a long-term memory and summarizing it away would destroy it silently.
   */
  public WorkingMemory compacted(int folded, String newSummary) {
    Objects.requireNonNull(newSummary, "newSummary");
    if (folded < 0 || folded > messages.size()) {
      throw new IllegalArgumentException(
          "cannot fold " + folded + " of " + messages.size() + " messages");
    }
    return new WorkingMemory(
        scope,
        List.copyOf(messages.subList(folded, messages.size())),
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

  /** The staging area without the memories whose ids are given; the rest stay in order. */
  public WorkingMemory withoutStaged(java.util.Set<String> ids) {
    Objects.requireNonNull(ids, "ids");
    var next = staged.stream().filter(record -> !ids.contains(record.id())).toList();
    return new WorkingMemory(
        scope, messages, summary, next, data, maxTokens, ttl, createdAt, lastAccessedAt);
  }

  /**
   * The turn with id {@code turnId} ({@link MemoryMessage#turnId()}), failed and hidden turns
   * included (#278): a turn is forgotten by id whatever its marks.
   */
  public Optional<MemoryMessage> turn(String turnId) {
    Objects.requireNonNull(turnId, "turnId");
    return messages.stream().filter(message -> message.turnId().equals(turnId)).findFirst();
  }

  /** The same session without the turn whose id is {@code turnId}; unchanged when none (#278). */
  public WorkingMemory withoutTurn(String turnId) {
    Objects.requireNonNull(turnId, "turnId");
    var next = messages.stream().filter(message -> !message.turnId().equals(turnId)).toList();
    return new WorkingMemory(
        scope, next, summary, staged, data, maxTokens, ttl, createdAt, lastAccessedAt);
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

  /**
   * A rough token count for the transcript and summary.
   *
   * <p>Deliberately a heuristic — four characters per token — and named as an estimate so nobody
   * mistakes it for a tokenizer's answer. Working memory's budget decides when to compact, and
   * being approximately right early beats being exactly right after loading a tokenizer this module
   * has no business depending on. A caller that needs precision supplies its own count.
   */
  public int estimatedTokens() {
    long characters = summary.map(String::length).orElse(0);
    for (var message : messages) {
      characters += message.content().length();
    }
    return (int) Math.min(Integer.MAX_VALUE, characters / 4);
  }

  /** Whether the transcript has outgrown its budget and should be compacted. */
  public boolean isOverBudget() {
    return estimatedTokens() > maxTokens;
  }

  /**
   * Session data key, followed by a turn's time, that marks the turn hidden (#349): a framework
   * took it out of the conversation (LangChain4j's output guardrail removing a rejected answer, or
   * a chat memory's {@code clear()}). A hidden turn stays in the transcript, for erasure and audit,
   * and is treated as a failed one is: out of {@link #contextMessages()} and {@link
   * #unpersistedMessages()}, so neither handed back to a model nor extracted; compaction may fold
   * it, and leaves it out of the summary. The mark names a turn by its id ({@link
   * MemoryMessage#id()}), unique in the session, so two turns sharing a time never share it.
   */
  public static final String HIDDEN_PREFIX = "wm.hidden:";

  /** Whether {@code message} is marked hidden in this session's data ({@link #HIDDEN_PREFIX}). */
  public boolean isHidden(MemoryMessage message) {
    return data.containsKey(hiddenKey(message));
  }

  /**
   * The turns extraction has not consumed yet, in order. A failed turn (#296) is never among them:
   * a question nobody answered is not conversation to learn from; nor is a hidden turn (#349),
   * which a framework took out of the conversation. A hidden turn shown again is offered then.
   */
  public List<MemoryMessage> unpersistedMessages() {
    return messages.stream()
        .filter(message -> !message.isPersisted() && !message.isFailed() && !isHidden(message))
        .toList();
  }

  /**
   * The transcript as conversation, in order: every turn except the failed ones (#296) and the
   * hidden ones (#349). This is what any surface that hands earlier turns back to a model, or reads
   * them as what was said, reads; {@link #messages()} is the full transcript, failed and hidden
   * turns included, and a surface showing it marks them ({@link MemoryMessage#isFailed()}, {@link
   * #isHidden}).
   */
  public List<MemoryMessage> contextMessages() {
    return messages.stream().filter(message -> !message.isFailed() && !isHidden(message)).toList();
  }

  /**
   * The same estimate as {@link #estimatedTokens()} (#225). It was a second estimate (rounded up,
   * messages only) compared against the same budget, so the two names answered one question
   * differently.
   */
  public int tokenEstimate() {
    return estimatedTokens();
  }

  /** The same check as {@link #isOverBudget()} (#225), the one auto-compaction acts on. */
  public boolean needsSummarization() {
    return isOverBudget();
  }
}
