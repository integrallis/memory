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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Which AI Service invocation added which user turn to a {@link MemoryChatMemory} (#349), by
 * identity: no words are compared.
 *
 * <p>LangChain4j hands a {@code ChatMemory} no invocation id: {@code ChatMemoryProvider.get(Object
 * memoryId)} and {@code ChatMemory.add(ChatMessage)} are all it calls ({@code
 * ChatMemoryProvider.java:23}, {@code ChatMemory.java} 1.6.0 {@code :26}, 1.17.2 {@code :29},
 * 1.23.0 {@code :34}). What it does give is a thread: on every supported line the AI Service fires
 * the started event and then adds the user's message, augmented and passed through input
 * guardrails, in one call on the calling thread ({@code DefaultAiServices.java} 1.6.0 {@code
 * :250}/{@code :311}, 1.17.2 {@code :209}/{@code :267}, 1.23.0 {@code :408}/{@code :1026} for every
 * return type that is neither asynchronous nor reactive), and listeners run synchronously on the
 * firing thread. So the capture listener pushes the invocation on this thread's stack at its
 * started event ({@link #started}), and the memory's next user-message add on this thread, for that
 * conversation, is that invocation's question ({@link #claim}): the exact turn stored, whatever its
 * words. A stack, because an AI service may run inside another's invocation (an input guardrail
 * that asks a model): the inner one is pushed above and leaves when it ends, and the outer one's
 * question is claimed after it.
 *
 * <p>An invocation leaves the thread's stack when its question is claimed, when its outcome is
 * reported (on any thread; an entry that has ended is skipped and dropped), and, from LangChain4j
 * 1.17.0 on, when it issues its model request without having added a question here (the service
 * keeps its history elsewhere): {@code AiServiceRequestIssuedEvent} fires after the add and before
 * the model call ({@code AiServiceTokenStream.java} 1.17.2 {@code :252}, {@code ToolService.java}
 * {@code :819}; 1.23.0 {@code DefaultAiServices.java:876}, {@code ToolService.java:1794}). 1.6.0
 * defines that event but never fires it, so there an invocation whose service keeps its history
 * elsewhere stays on the thread until it ends, and a user message added on that thread to the same
 * conversation outside any invocation in the meantime would be taken for its question.
 *
 * <p>An asynchronous or reactive method (1.23.0) adds its question off the calling thread, through
 * {@code ChatMemory.addAsync}; the listener leaves such an invocation off the thread ({@link
 * AsyncServices}), so its question is claimed by no invocation and its failure is not marked.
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
    final List<String> rewrites = new ArrayList<>();
    boolean refused;
    MemoryMessage turn;
    boolean ended;

    Entry(UUID id, MemoryScope scope, String question, boolean onThread) {
      this.id = id;
      this.scope = scope;
      this.question = question;
      this.onThread = onThread;
    }

    /** The question as an input guardrail left it: its last rewrite, else the question. */
    String text() {
      return rewrites.isEmpty() ? question : rewrites.getLast();
    }
  }

  /** The invocation on its outcome: what was recorded of it, or nothing if it was not tracked. */
  record Settled(
      boolean known,
      MemoryScope scope,
      String text,
      boolean refused,
      boolean onThread,
      MemoryMessage turn) {
    static Settled unknown() {
      return new Settled(false, null, null, false, false, null);
    }

    boolean claimed() {
      return turn != null;
    }
  }

  /** The invocations running on this thread, innermost last. */
  private final ThreadLocal<ArrayDeque<Entry>> running = new ThreadLocal<>();

  /** Every tracked invocation, oldest first. Guarded by {@code this}. */
  private final LinkedHashMap<UUID, Entry> tracked = new LinkedHashMap<>();

  private final AtomicLong forgotten = new AtomicLong();
  private final AtomicLong unattributed = new AtomicLong();

  /**
   * An invocation started on this conversation, asking {@code question}; {@code onThread} false for
   * one known to add its question off this thread, which is then not pushed.
   */
  void started(MemoryScope scope, UUID id, String question, boolean onThread) {
    var entry = new Entry(id, scope, question, onThread);
    synchronized (this) {
      tracked.put(id, entry);
      var oldest = tracked.values().iterator();
      while (tracked.size() > LIMIT) {
        var gone = oldest.next();
        gone.ended = true;
        oldest.remove();
        forgotten.incrementAndGet();
      }
    }
    if (onThread) {
      var stack = running.get();
      if (stack == null) {
        stack = new ArrayDeque<>();
        running.set(stack);
      }
      stack.addLast(entry);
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
   * The memory stored a user message as {@code turn} on this conversation, on this thread: it is
   * the question of the innermost invocation on this thread that has not had one, when that
   * invocation is on this conversation. Answers that invocation; empty when there is none (the
   * message was added outside any invocation, or by an asynchronous one), which is counted.
   */
  Optional<UUID> claim(MemoryScope scope, MemoryMessage turn) {
    var stack = running.get();
    if (stack != null) {
      synchronized (this) {
        dropEnded(stack);
        if (!stack.isEmpty()) {
          var top = stack.peekLast();
          if (top.scope.equals(scope)) {
            top.turn = turn;
            stack.removeLast();
            clearIfEmpty(stack);
            return Optional.of(top.id);
          }
        }
      }
    }
    unattributed.incrementAndGet();
    return Optional.empty();
  }

  /**
   * The invocation issued its model request: if it is still on this thread without a question, its
   * service did not add one here, and it leaves the thread.
   */
  void requestIssued(UUID id) {
    var stack = running.get();
    if (stack == null) {
      return;
    }
    synchronized (this) {
      stack.removeIf(entry -> entry.id.equals(id) && entry.turn == null);
      clearIfEmpty(stack);
    }
  }

  /** The invocation ended: forgets it, takes it off this thread, and answers what was recorded. */
  Settled settle(UUID id) {
    Entry entry;
    synchronized (this) {
      entry = tracked.remove(id);
      if (entry != null) {
        entry.ended = true;
      }
    }
    var stack = running.get();
    if (stack != null) {
      synchronized (this) {
        stack.removeIf(e -> e.id.equals(id));
        clearIfEmpty(stack);
      }
    }
    if (entry == null) {
      return Settled.unknown();
    }
    synchronized (this) {
      return new Settled(
          true, entry.scope, entry.text(), entry.refused, entry.onThread, entry.turn);
    }
  }

  private void dropEnded(ArrayDeque<Entry> stack) {
    while (!stack.isEmpty() && (stack.peekLast().ended || stack.peekLast().turn != null)) {
      stack.removeLast();
    }
  }

  private void clearIfEmpty(ArrayDeque<Entry> stack) {
    if (stack.isEmpty()) {
      running.remove();
    }
  }

  /** What this thread's stack holds, raw, for tests of what is left on a thread. */
  List<UUID> onThisThread() {
    var stack = running.get();
    if (stack == null) {
      return List.of();
    }
    synchronized (this) {
      return stack.stream().map(entry -> entry.id).toList();
    }
  }

  /** How many invocations the bound forgot while tracked. */
  long forgotten() {
    return forgotten.get();
  }

  /** How many user messages were added with no invocation on the thread to own them. */
  long unattributed() {
    return unattributed.get();
  }
}
