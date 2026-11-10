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
package com.integrallis.memory.langchain4j;

import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryScope;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Which AI Service invocation added which turns to a {@link MemoryChatMemory} (#349), by identity:
 * no words are compared.
 *
 * <p>LangChain4j hands a {@code ChatMemory} no invocation id: {@code ChatMemoryProvider.get(Object
 * memoryId)} and {@code ChatMemory.add(ChatMessage)} are all it calls ({@code
 * ChatMemoryProvider.java:23}, {@code ChatMemory.java} 1.6.0 {@code :26}, 1.17.2 {@code :29},
 * 1.23.0 {@code :34}); an upstream issue proposes that the invocation's identity reach chat-memory
 * operations (langchain4j/langchain4j#7047). What it does give is a thread: on every supported line
 * the AI Service fires the started event and then adds the user's message, augmented and passed
 * through input guardrails, in one call on the calling thread ({@code DefaultAiServices.java} 1.6.0
 * {@code :250}/{@code :311}, 1.17.2 {@code :209}/{@code :267}, 1.23.0 {@code :408}/{@code :1026}
 * for every return type that is neither asynchronous nor reactive), and listeners run synchronously
 * on the firing thread. So the capture listener puts the invocation on that thread's stack at its
 * started event ({@link #started}), and the memory's next user-message add on that thread, for that
 * conversation, is that invocation's question ({@link #claimQuestion}). The invocation stays on the
 * stack until its outcome, and every other turn added on that thread while it is innermost (model
 * answers, tool requests and results of a blocking call) is its own too ({@link #attribute}). A
 * turn added on a thread with no invocation on it (a streaming response arrives on the model's
 * thread) is the invocation's when it is the only one running on that conversation with its
 * question claimed; otherwise it is no invocation's, and counted. A stack, because an AI service
 * may run inside another's invocation (an input guardrail that asks a model): the inner one is
 * pushed above and leaves when it ends.
 *
 * <p>An invocation leaves its thread's stack on its outcome, reported on any thread, and, from
 * LangChain4j 1.17.0 on, when it issues its model request without having added a question here (its
 * service keeps its history elsewhere): {@code AiServiceRequestIssuedEvent} fires after the add and
 * before the model call ({@code AiServiceTokenStream.java} 1.17.2 {@code :252}, {@code
 * ToolService.java} {@code :819}; 1.23.0 {@code DefaultAiServices.java:876}, {@code
 * ToolService.java:1794}). 1.6.0 has no such event, so there an invocation whose service keeps its
 * history elsewhere stays on its thread until it ends, and a user message added on that thread to
 * the same conversation outside any invocation meanwhile would be taken for its question.
 *
 * <p>An asynchronous or reactive method (1.23.0) adds its question off the calling thread, through
 * {@code ChatMemory.addAsync}; the listener leaves such an invocation off the thread ({@link
 * AsyncServices}), so its question is claimed by no invocation and its failure is not marked, until
 * LangChain4j names the invocation to the chat memory (langchain4j/langchain4j#7047).
 *
 * <p>Bounded: at most {@value #LIMIT} invocations are tracked; one more forgets the oldest, and
 * {@link #forgotten()} counts it.
 */
final class InvocationTurns {

  static final int LIMIT = 4096;

  /** An invocation, from its started event to its outcome. */
  static final class Entry {
    final UUID id;
    final MemoryScope scope;
    final String question;
    final boolean onThread;
    final Thread thread;
    final List<String> rewrites = new ArrayList<>();
    final List<MemoryMessage> added = new ArrayList<>();
    boolean refused;
    MemoryMessage turn;

    Entry(UUID id, MemoryScope scope, String question, boolean onThread, Thread thread) {
      this.id = id;
      this.scope = scope;
      this.question = question;
      this.onThread = onThread;
      this.thread = thread;
    }

    /** The question as an input guardrail left it: its last rewrite, else the question. */
    String text() {
      return rewrites.isEmpty() ? question : rewrites.getLast();
    }
  }

  /**
   * The invocation on its outcome: what was recorded of it, or nothing if it was not tracked.
   * {@code added} is every other turn it added (answers, tool requests and results), in order.
   */
  record Settled(
      boolean known,
      MemoryScope scope,
      String text,
      boolean refused,
      boolean onThread,
      MemoryMessage turn,
      List<MemoryMessage> added) {
    static Settled unknown() {
      return new Settled(false, null, null, false, false, null, List.of());
    }

    boolean claimed() {
      return turn != null;
    }
  }

  /** Each thread's running invocations, innermost last. Guarded by {@code this}. */
  private final Map<Thread, ArrayDeque<Entry>> stacks = new HashMap<>();

  /** Every tracked invocation, oldest first. Guarded by {@code this}. */
  private final LinkedHashMap<UUID, Entry> tracked = new LinkedHashMap<>();

  private final AtomicLong forgotten = new AtomicLong();
  private final AtomicLong unattributed = new AtomicLong();
  private final AtomicLong unattributedTurns = new AtomicLong();

  /**
   * An invocation started on this conversation, asking {@code question}; {@code onThread} false for
   * one known to add its question off this thread, which is then not pushed.
   */
  synchronized void started(MemoryScope scope, UUID id, String question, boolean onThread) {
    var entry = new Entry(id, scope, question, onThread, Thread.currentThread());
    tracked.put(id, entry);
    var oldest = tracked.values().iterator();
    while (tracked.size() > LIMIT) {
      var gone = oldest.next();
      oldest.remove();
      unstack(gone);
      forgotten.incrementAndGet();
    }
    if (onThread) {
      stacks.computeIfAbsent(entry.thread, t -> new ArrayDeque<>()).addLast(entry);
    }
  }

  /** An input guardrail rewrote the invocation's question to {@code text}. */
  synchronized void rewrote(UUID id, String text) {
    var entry = tracked.get(id);
    if (entry != null && text != null) {
      entry.rewrites.add(text);
    }
  }

  /** An input guardrail refused the invocation's question. */
  synchronized void refused(UUID id) {
    var entry = tracked.get(id);
    if (entry != null) {
      entry.refused = true;
    }
  }

  /**
   * The memory stored a user message as {@code turn}: it is the question of the innermost
   * invocation on this thread, when that invocation is on this conversation and has none yet.
   * Answers that invocation; empty when there is none, which is counted.
   */
  synchronized Optional<UUID> claimQuestion(MemoryScope scope, MemoryMessage turn) {
    var stack = stacks.get(Thread.currentThread());
    if (stack != null && !stack.isEmpty()) {
      var top = stack.peekLast();
      if (top.scope.equals(scope) && top.turn == null) {
        top.turn = turn;
        return Optional.of(top.id);
      }
    }
    unattributed.incrementAndGet();
    return Optional.empty();
  }

  /**
   * The memory stored another turn (an answer, a tool request or result): it is the innermost
   * claimed invocation's on this thread, else the only claimed invocation running on this
   * conversation; else no invocation's, which is counted.
   */
  synchronized void attribute(MemoryScope scope, MemoryMessage turn) {
    var owner = owner(scope);
    if (owner == null) {
      unattributedTurns.incrementAndGet();
    } else {
      owner.added.add(turn);
    }
  }

  private Entry owner(MemoryScope scope) {
    var stack = stacks.get(Thread.currentThread());
    if (stack != null && !stack.isEmpty()) {
      var top = stack.peekLast();
      return top.scope.equals(scope) && top.turn != null ? top : null;
    }
    Entry only = null;
    for (var entry : tracked.values()) {
      if (entry.scope.equals(scope) && entry.turn != null) {
        if (only != null) {
          return null;
        }
        only = entry;
      }
    }
    return only;
  }

  /**
   * The question of the innermost invocation on this thread, on this conversation, when it has
   * claimed one: the window the model is given must hold it and everything added after it.
   */
  synchronized Optional<MemoryMessage> currentQuestion(MemoryScope scope) {
    var stack = stacks.get(Thread.currentThread());
    if (stack == null || stack.isEmpty()) {
      return Optional.empty();
    }
    var top = stack.peekLast();
    return top.scope.equals(scope) ? Optional.ofNullable(top.turn) : Optional.empty();
  }

  /**
   * The invocation issued its model request: if it is still on this thread without a question, its
   * service did not add one here, and it leaves the thread.
   */
  synchronized void requestIssued(UUID id) {
    var entry = tracked.get(id);
    if (entry != null && entry.turn == null) {
      unstack(entry);
    }
  }

  /** The invocation ended: forgets it, takes it off its thread, and answers what was recorded. */
  synchronized Settled settle(UUID id) {
    var entry = tracked.remove(id);
    if (entry == null) {
      return Settled.unknown();
    }
    unstack(entry);
    return new Settled(
        true,
        entry.scope,
        entry.text(),
        entry.refused,
        entry.onThread,
        entry.turn,
        List.copyOf(entry.added));
  }

  private void unstack(Entry entry) {
    var stack = stacks.get(entry.thread);
    if (stack != null) {
      stack.remove(entry);
      if (stack.isEmpty()) {
        stacks.remove(entry.thread);
      }
    }
  }

  /** What this thread's stack holds, raw, for tests of what is left on a thread. */
  synchronized List<UUID> onThisThread() {
    var stack = stacks.get(Thread.currentThread());
    return stack == null ? List.of() : stack.stream().map(entry -> entry.id).toList();
  }

  /** How many invocations the bound forgot while tracked. */
  long forgotten() {
    return forgotten.get();
  }

  /** How many user messages were added with no invocation on the thread to own them. */
  long unattributed() {
    return unattributed.get();
  }

  /** How many other turns were added with no invocation to own them. */
  long unattributedTurns() {
    return unattributedTurns.get();
  }
}
