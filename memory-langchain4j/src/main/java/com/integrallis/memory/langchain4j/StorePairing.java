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
import java.util.Deque;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * What a {@link MemoryChatMemoryStore} and the {@link ConversationCaptureListener}s paired with it
 * share (#349): which invocation wrote which user turn through the store.
 *
 * <p>LangChain4j fires an invocation's started event before its {@code ChatMemory} adds the user's
 * message, on every supported line (1.6.0 {@code DefaultAiServices.java:250} then {@code :311};
 * 1.17.2 {@code :209} then {@code :267}; 1.23.0 {@code :408} then {@code :1026}), and dispatches
 * listeners synchronously. So a paired listener announces the invocation ({@link #expect}) before
 * the store saves the window that ends with that message, and the store hands the stored turn to
 * the oldest invocation announced for that session that has not had one yet ({@link #claim}). On
 * the invocation's outcome the listener takes it back ({@link #settle}): a failure marks that exact
 * turn failed, a completion leaves it as the store wrote it.
 *
 * <p>Invocations are matched to turns per session in the order they started. Two invocations that
 * run at once on one conversation can therefore swap turns; LangChain4j's own {@code ChatMemory}
 * does not order concurrent invocations on one memory id either.
 */
final class StorePairing {

  /** The user turn the store saved for an invocation, as stored. */
  record Claim(MemoryScope scope, MemoryMessage turn) {}

  /** Per session, the invocations announced and not yet given a turn, oldest first. */
  private final Map<MemoryScope, Deque<UUID>> expected = new ConcurrentHashMap<>();

  private final Map<UUID, Claim> claimed = new ConcurrentHashMap<>();

  /** A paired listener saw this invocation start on this session. */
  void expect(MemoryScope scope, UUID invocation) {
    expected.compute(
        scope,
        (key, queue) -> {
          var next = queue == null ? new ArrayDeque<UUID>() : queue;
          next.addLast(invocation);
          return next;
        });
  }

  /**
   * The store saved a window ending with this user turn: it belongs to the oldest invocation
   * announced on the session. False when no paired listener announced one.
   */
  boolean claim(MemoryScope scope, MemoryMessage turn) {
    var owner = new UUID[1];
    expected.computeIfPresent(
        scope,
        (key, queue) -> {
          owner[0] = queue.pollFirst();
          return queue.isEmpty() ? null : queue;
        });
    if (owner[0] == null) {
      return false;
    }
    claimed.put(owner[0], new Claim(scope, turn));
    return true;
  }

  /**
   * The invocation ended: forgets it, and answers with the turn the store saved for it, if any. An
   * invocation that never reached the store (no chat memory, or it failed before the message was
   * added) has none.
   */
  Optional<Claim> settle(MemoryScope scope, UUID invocation) {
    expected.computeIfPresent(
        scope,
        (key, queue) -> {
          queue.remove(invocation);
          return queue.isEmpty() ? null : queue;
        });
    return Optional.ofNullable(claimed.remove(invocation));
  }
}
