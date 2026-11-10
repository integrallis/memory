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
import java.util.IdentityHashMap;
import java.util.List;

/**
 * One conversation's recent views, as {@link MemoryChatMemory#messages()} handed them out, and the
 * message objects its adds stored (#349).
 *
 * <p>LangChain4j treats what {@code ChatMemory.messages()} returns as the whole conversation: an
 * output guardrail that removes a message reads {@code messages()}, calls {@code clear()} and adds
 * the rest back ({@code OutputGuardrailExecutor.java} 1.17.2 {@code :121-132}, 1.23.0 {@code
 * :229-240}); a compensated tool rewrites memory with {@code set} on a copy of {@code messages()}
 * ({@code ToolService.java} 1.17.2 {@code :682-700}, 1.23.0 {@code :1594}). Every call hands out
 * new message objects, each belonging to exactly one view, so an object added back names its turn,
 * and {@code set} acts on the view that issued the objects it is given.
 *
 * <p><b>Not thread-safe on purpose.</b> Every access happens inside {@code
 * WorkingMemorySessions.serialized} for the conversation's session: one lock guards the session and
 * this object, so no second lock can be taken in the other order (an application that nests
 * chat-memory calls inside {@code serialized} for the same session cannot deadlock against them).
 * The views a running invocation read are also kept with the invocation ({@link InvocationTurns}),
 * so they do not depend on this registry's bound.
 */
final class ChatView {

  /** How many views of a conversation are kept, newest first. */
  static final int KEPT = 16;

  /** How many reading threads' latest views are kept. */
  static final int READERS = 64;

  /** How many objects stored by adds are remembered. */
  static final int REMEMBERED = 1024;

  /** One read: the objects it handed out, and the turn each shows (null for a summary note). */
  static final class View {
    final Thread reader = Thread.currentThread();
    final List<ChatMessage> messages = new ArrayList<>();
    final IdentityHashMap<ChatMessage, MemoryMessage> turns = new IdentityHashMap<>();

    /** {@link ChatView#hides()} when this view was registered: none of its turns was hidden. */
    long hides;

    boolean holds(ChatMessage message) {
      return turns.containsKey(message);
    }
  }

  private final ArrayDeque<View> views = new ArrayDeque<>();

  /** Each reading thread's latest view, the {@value #READERS} most recent readers. */
  private final java.util.LinkedHashMap<Thread, View> lastByReader =
      new java.util.LinkedHashMap<>(16, 0.75f, true);

  /** How many times this memory hid turns of the conversation since this object was made. */
  private long hides;

  private final IdentityHashMap<ChatMessage, MemoryMessage> stored = new IdentityHashMap<>();
  private final ArrayDeque<ChatMessage> storedOrder = new ArrayDeque<>();

  /** Records a view, built in full, as handed out. */
  void register(View view) {
    view.hides = hides;
    views.addLast(view);
    while (views.size() > KEPT) {
      views.removeFirst();
    }
    lastByReader.put(view.reader, view);
    var eldest = lastByReader.keySet().iterator();
    while (lastByReader.size() > READERS) {
      eldest.next();
      eldest.remove();
    }
  }

  /**
   * The kept view that issued {@code message}, or null: the newest {@value #KEPT} views, and each
   * reading thread's own latest view however many others read since, so a thread adding back what
   * it just read never stores it twice.
   */
  View viewOf(ChatMessage message) {
    var mine = lastByReader.get(Thread.currentThread());
    if (mine != null && mine.holds(message)) {
      return mine;
    }
    for (var it = views.descendingIterator(); it.hasNext(); ) {
      var view = it.next();
      if (view.holds(message)) {
        return view;
      }
    }
    for (var view : lastByReader.values()) {
      if (view.holds(message)) {
        return view;
      }
    }
    return null;
  }

  /** Turns of the conversation were hidden: a view registered before may show one of them. */
  void hid() {
    hides++;
  }

  /** How many times turns of the conversation were hidden. */
  long hides() {
    return hides;
  }

  /** How many views are kept now. */
  int size() {
    return views.size();
  }

  /** Remembers that an add stored {@code message} as {@code turn}. */
  void stored(ChatMessage message, MemoryMessage turn) {
    if (stored.put(message, turn) == null) {
      storedOrder.addLast(message);
    }
    while (storedOrder.size() > REMEMBERED) {
      stored.remove(storedOrder.removeFirst());
    }
  }

  /** The turn an add stored {@code message} as, or null. */
  MemoryMessage storedAs(ChatMessage message) {
    return stored.get(message);
  }
}
