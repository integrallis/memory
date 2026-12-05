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

import com.integrallis.memory.api.model.MemoryScope;
import dev.langchain4j.data.message.ChatMessage;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.Collections;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The reads a {@link MemoryChatMemoryStore} from a provider handed out (#507 review): each message
 * object a read returned, by identity and weakly held, to the conversation, the stored turn it
 * stands for and the read it came from. Any save, on any thread, recognises the objects of any read
 * still held by the caller; LangChain4j's {@code MessageWindowChatMemory} keeps the objects of its
 * read in the window it saves, so the read a window was computed from is known from the window
 * itself. Nothing here keeps a message alive: an entry goes when its object is collected.
 *
 * <p>Thread-safe. A read is an immutable snapshot of the turn ids it handed out, plus the turns the
 * saves computed from it stored, so a later save from the same objects sees them as kept.
 */
final class StoreReads {

  /** One read: the conversation and every turn id it handed out or a save from it stored. */
  static final class Read {
    final MemoryScope scope;
    final Set<String> turnIds = Collections.newSetFromMap(new ConcurrentHashMap<>());

    Read(MemoryScope scope) {
      this.scope = scope;
    }
  }

  /** What a message object stands for: its turn and the read that handed it out. */
  record Handed(String turnId, Read read) {}

  /** A message held weakly and compared by identity. */
  private static final class Key extends WeakReference<ChatMessage> {
    private final int hash;

    Key(ChatMessage message, ReferenceQueue<ChatMessage> queue) {
      super(message, queue);
      this.hash = System.identityHashCode(message);
    }

    @Override
    public int hashCode() {
      return hash;
    }

    @Override
    public boolean equals(Object other) {
      if (this == other) {
        return true;
      }
      if (!(other instanceof Key key)) {
        return false;
      }
      var mine = get();
      return mine != null && mine == key.get();
    }
  }

  private final Map<Key, Handed> handed = new ConcurrentHashMap<>();
  private final ReferenceQueue<ChatMessage> collected = new ReferenceQueue<>();

  /** A new read of {@code scope}, handing out {@code messages} for the turns they stand for. */
  Read read(MemoryScope scope, Map<ChatMessage, String> messages) {
    expunge();
    var read = new Read(Objects.requireNonNull(scope, "scope"));
    messages.forEach(
        (message, turnId) -> {
          read.turnIds.add(turnId);
          handed.put(new Key(message, collected), new Handed(turnId, read));
        });
    return read;
  }

  /** What {@code message} stands for in {@code scope}, when a read handed it out. */
  Optional<Handed> recognise(MemoryScope scope, ChatMessage message) {
    expunge();
    var found = handed.get(new Key(message, null));
    return found != null && found.read().scope.equals(scope)
        ? Optional.of(found)
        : Optional.empty();
  }

  /** A save from {@code read} stored {@code message} as {@code turnId}. */
  void stored(Read read, ChatMessage message, String turnId) {
    read.turnIds.add(turnId);
    handed.put(new Key(message, collected), new Handed(turnId, read));
  }

  /** The turns of {@code read} a save from it did not carry: the save's evictions. */
  static Set<String> evicted(Read read, Set<String> kept) {
    var evicted = new HashSet<>(read.turnIds);
    evicted.removeAll(kept);
    return evicted;
  }

  private void expunge() {
    java.lang.ref.Reference<? extends ChatMessage> gone;
    while ((gone = collected.poll()) != null) {
      handed.remove(gone);
    }
  }

  /** How many message objects are recognised now; for tests. */
  int size() {
    expunge();
    return handed.size();
  }
}
