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
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * One conversation's view, as {@link MemoryChatMemory} last handed it to LangChain4j (#349).
 *
 * <p>LangChain4j treats what {@code ChatMemory.messages()} returns as the whole conversation: an
 * output guardrail that removes a message reads {@code messages()}, calls {@code clear()} and adds
 * the rest back ({@code OutputGuardrailExecutor.java} 1.17.2 {@code :121-132}, 1.23.0 {@code
 * :230-241}); a compensated tool rewrites memory with {@code set} on a copy of {@code messages()}
 * ({@code ToolService.java} 1.17.2 {@code :682-700}, 1.23.0 {@code :1594}). So those operations act
 * on the last view only, and recognise its messages by object identity: the instances handed out
 * map back to the exact turns they show, and an instance taken out by {@code clear()} and added
 * back is the turn it was, put back in place.
 *
 * <p>Instances are also kept per turn ({@code reuse}) so that successive views hand out the same
 * objects; that is a shortcut only, bounded, and correctness does not depend on it: a turn is
 * rebuilt from its text and the tool data kept with it ({@link ToolCalls}).
 */
final class ChatView {

  private static final int REUSED = 1024;

  private final boolean reuse;

  /** Guarded by {@code this}. */
  private final LinkedHashMap<String, ChatMessage> instances = new LinkedHashMap<>();

  /**
   * The last view handed out, and the turn each of its instances shows. Guarded by {@code this}.
   */
  private final IdentityHashMap<ChatMessage, MemoryMessage> shown = new IdentityHashMap<>();

  private List<ChatMessage> last;

  /** Instances taken out of the view by {@code clear()}, with the turns as removed. */
  private final IdentityHashMap<ChatMessage, MemoryMessage> cleared = new IdentityHashMap<>();

  ChatView(boolean reuse) {
    this.reuse = reuse;
  }

  /** Records {@code window} as the view handed out, and answers its messages. */
  synchronized List<ChatMessage> show(List<MemoryMessage> window, Map<String, String> data) {
    shown.clear();
    var view = new ArrayList<ChatMessage>(window.size());
    for (var turn : window) {
      var key = keyOf(turn);
      var message = reuse ? instances.get(key) : null;
      if (message == null) {
        message = ToolCalls.rebuild(turn, data);
        if (reuse) {
          keep(key, message);
        }
      }
      shown.put(message, turn);
      view.add(message);
    }
    last = List.copyOf(view);
    return view;
  }

  /** {@code message} was just stored as {@code turn}: later views hand out this very object. */
  synchronized void stored(MemoryMessage turn, ChatMessage message) {
    if (reuse) {
      keep(keyOf(turn), message);
    }
  }

  private void keep(String key, ChatMessage message) {
    instances.put(key, message);
    var oldest = instances.keySet().iterator();
    while (instances.size() > REUSED) {
      oldest.next();
      oldest.remove();
    }
  }

  /** The last view handed out, or null when none was. */
  synchronized List<ChatMessage> last() {
    return last;
  }

  /** The turn an instance of the last view shows, or null when it is not in it. */
  synchronized MemoryMessage turnOf(ChatMessage message) {
    return shown.get(message);
  }

  /** {@code removed} were taken out of the view: their instances may be added back. */
  synchronized void cleared(Map<ChatMessage, MemoryMessage> removed) {
    cleared.putAll(removed);
    shown.clear();
    last = null;
  }

  /** The turn an instance taken out by {@code clear()} was, now forgotten; null if it was not. */
  synchronized MemoryMessage takeCleared(ChatMessage message) {
    return cleared.remove(message);
  }

  /** The view changed under the instances handed out ({@code set}): the next one is fresh. */
  synchronized void invalidate() {
    shown.clear();
    last = null;
  }

  private static String keyOf(MemoryMessage turn) {
    return turn.role() + "\u0000" + turn.createdAt();
  }
}
