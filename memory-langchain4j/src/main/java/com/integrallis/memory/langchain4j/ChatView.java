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
import dev.langchain4j.data.message.ChatMessage;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

/**
 * One conversation's views, as {@link MemoryChatMemory#messages()} handed them out (#349).
 *
 * <p>LangChain4j treats what {@code ChatMemory.messages()} returns as the whole conversation: an
 * output guardrail that removes a message reads {@code messages()}, calls {@code clear()} and adds
 * the rest back ({@code OutputGuardrailExecutor.java} 1.17.2 {@code :121-132}, 1.23.0 {@code
 * :230-241}); a compensated tool rewrites memory with {@code set} on a copy of {@code messages()}
 * ({@code ToolService.java} 1.17.2 {@code :682-700}, 1.23.0 {@code :1594}). Several invocations may
 * read a conversation at once, so a view belongs to the read that made it, not to the conversation:
 * every call hands out new message objects, each belonging to exactly one view, and an operation is
 * resolved against the view that issued the objects it is given.
 *
 * <p>{@code clear()} cannot name its view, so it is resolved by what is added back: it opens a
 * pending clear; the first object of a view added back names that view; the clear completes at the
 * next read, the next new message, the next {@code set} or {@code clear}, and then removes that
 * view's turns that were not added back, and no others. A clear nothing was added back to is
 * resolved to the view last read on the clearing thread. A turn removed this way is restored, in
 * place, if one of its view's objects is added back later.
 *
 * <p>Hard rules: no operation removes a turn its view did not show; no turn is stored twice; an
 * object already stored is never appended again.
 *
 * <p>Bounded: the newest {@value #KEPT} views, {@value #REMEMBERED} removed turns and {@value
 * #REMEMBERED} stored objects are kept per conversation; the provider bounds the conversations and
 * drops one when its session leaves working memory.
 */
final class ChatView {

  static final int KEPT = 16;
  static final int REMEMBERED = 1024;

  /** One read: the objects it handed out, and the turn each shows (null for a summary note). */
  static final class View {
    final Thread reader = Thread.currentThread();
    final List<ChatMessage> messages = new ArrayList<>();
    final IdentityHashMap<ChatMessage, MemoryMessage> turns = new IdentityHashMap<>();

    boolean holds(ChatMessage message) {
      return turns.containsKey(message);
    }
  }

  /** An object of a view, and the turn it shows, that an operation takes out. */
  record Gone(ChatMessage message, MemoryMessage turn) {}

  /** A clear awaiting the objects added back, which name its view. */
  private static final class Pending {
    final Thread clearer = Thread.currentThread();
    View target;
    final Set<ChatMessage> readded = Collections.newSetFromMap(new IdentityHashMap<>());
  }

  /** Guarded by {@code this}. */
  private final ArrayDeque<View> views = new ArrayDeque<>();

  private Pending pending;

  /** Objects whose turns an operation removed, restorable by adding the object back. */
  private final IdentityHashMap<ChatMessage, MemoryMessage> removed = new IdentityHashMap<>();

  private final ArrayDeque<ChatMessage> removedOrder = new ArrayDeque<>();

  /** Objects stored by an add, so adding the same object again stores nothing. */
  private final IdentityHashMap<ChatMessage, MemoryMessage> stored = new IdentityHashMap<>();

  private final ArrayDeque<ChatMessage> storedOrder = new ArrayDeque<>();

  /** Records a view, built in full, as handed out. */
  synchronized void register(View view) {
    views.addLast(view);
    while (views.size() > KEPT) {
      views.removeFirst();
    }
  }

  /** The view that issued {@code message}, or null. */
  synchronized View viewOf(ChatMessage message) {
    for (var it = views.descendingIterator(); it.hasNext(); ) {
      var view = it.next();
      if (view.holds(message)) {
        return view;
      }
    }
    return null;
  }

  /** The view last read on this thread, or null. */
  synchronized View lastReadHere() {
    var here = Thread.currentThread();
    for (var it = views.descendingIterator(); it.hasNext(); ) {
      var view = it.next();
      if (view.reader == here) {
        return view;
      }
    }
    return null;
  }

  synchronized void stored(ChatMessage message, MemoryMessage turn) {
    remember(stored, storedOrder, message, turn);
  }

  synchronized boolean alreadyStored(ChatMessage message) {
    return stored.containsKey(message);
  }

  synchronized MemoryMessage takeRemoved(ChatMessage message) {
    return removed.remove(message);
  }

  synchronized void removed(ChatMessage message, MemoryMessage turn) {
    remember(removed, removedOrder, message, turn);
  }

  private static void remember(
      IdentityHashMap<ChatMessage, MemoryMessage> map,
      ArrayDeque<ChatMessage> order,
      ChatMessage message,
      MemoryMessage turn) {
    if (map.put(message, turn) == null) {
      order.addLast(message);
    }
    while (order.size() > REMEMBERED) {
      map.remove(order.removeFirst());
    }
  }

  // --- The pending clear -------------------------------------------------------

  /** Opens a pending clear; complete any pending one first. */
  synchronized void openClear() {
    pending = new Pending();
  }

  synchronized boolean clearPending() {
    return pending != null;
  }

  /**
   * An object of {@code view} was added back while a clear is pending: the first names the view.
   * Answers whether it counts toward the pending clear.
   */
  synchronized boolean readded(View view, ChatMessage message) {
    if (pending == null) {
      return false;
    }
    if (pending.target == null) {
      pending.target = view;
    }
    if (pending.target == view) {
      pending.readded.add(message);
      return true;
    }
    return false;
  }

  /**
   * A copy of an object of the pending clear's view (equal, not the same object) was added back, as
   * a wrapper that copies messages does: answers the object it copies, counted as added back; null
   * when it copies none.
   */
  synchronized ChatMessage readdedCopy(ChatMessage copy) {
    if (pending == null) {
      return null;
    }
    var view = pending.target != null ? pending.target : lastReadOn(pending.clearer);
    if (view == null) {
      return null;
    }
    for (var message : view.messages) {
      var turn = view.turns.get(message);
      if (turn != null && !pending.readded.contains(message) && message.equals(copy)) {
        pending.target = view;
        pending.readded.add(message);
        return message;
      }
    }
    return null;
  }

  private View lastReadOn(Thread thread) {
    for (var it = views.descendingIterator(); it.hasNext(); ) {
      var view = it.next();
      if (view.reader == thread) {
        return view;
      }
    }
    return null;
  }

  /**
   * Completes the pending clear, if any: answers the objects of its view, with their turns, that
   * were not added back, which the caller removes; the clear is closed.
   */
  synchronized List<Gone> completeClear() {
    if (pending == null) {
      return List.of();
    }
    var view = pending.target != null ? pending.target : lastReadOn(pending.clearer);
    var readded = pending.readded;
    pending = null;
    if (view == null) {
      return List.of();
    }
    var gone = new ArrayList<Gone>();
    for (var message : view.messages) {
      var turn = view.turns.get(message);
      if (turn != null && turn.role() != MemoryMessage.Role.SYSTEM && !readded.contains(message)) {
        gone.add(new Gone(message, turn));
      }
    }
    return gone;
  }
}
