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
import com.integrallis.memory.core.WorkingMemorySessions;
import java.lang.ref.WeakReference;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * The {@link MemoryChatMemoryProvider}s built over one {@link WorkingMemorySessions} (#349): one
 * extraction gate and one session-gone callback per sessions instance, which consult the live
 * providers, held weakly. So building providers per request or per tenant adds no gate, and a
 * provider the application drops is collected and stops being consulted.
 */
final class SessionProviders {

  private static final Map<WorkingMemorySessions, SessionProviders> BY_SESSIONS =
      Collections.synchronizedMap(new WeakHashMap<>());

  private final List<WeakReference<MemoryChatMemoryProvider>> providers =
      new CopyOnWriteArrayList<>();

  /**
   * Providers with an invocation not yet settled or decided, held strongly so their questions are
   * decided even if the application dropped them, and the only ones the gate consults: an idle
   * provider holds nothing back.
   */
  private final java.util.Set<MemoryChatMemoryProvider> busy =
      java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<>());

  static void hold(MemoryChatMemoryProvider provider) {
    var registry = BY_SESSIONS.get(provider.sessions());
    if (registry != null) {
      registry.busy.add(provider);
    }
  }

  static void release(MemoryChatMemoryProvider provider) {
    var registry = BY_SESSIONS.get(provider.sessions());
    if (registry != null) {
      registry.busy.remove(provider);
    }
  }

  /** How many providers over {@code sessions} have an invocation not yet settled or decided. */
  static int busy(WorkingMemorySessions sessions) {
    var registry = BY_SESSIONS.get(sessions);
    return registry == null ? 0 : registry.busy.size();
  }

  private SessionProviders() {}

  /** Registers {@code provider} with its sessions' one gate and callback, creating them once. */
  static void register(MemoryChatMemoryProvider provider, WorkingMemorySessions sessions) {
    var registry =
        BY_SESSIONS.computeIfAbsent(
            sessions,
            s -> {
              var created = new SessionProviders();
              // Neither callback refers to the sessions, so the weak key can be collected.
              s.addExtractionGate(created::eligible);
              s.onSessionGone(created::gone);
              s.registerTurnData(ToolCalls.PREFIX);
              s.registerTurnData(ContentParts.PREFIX);
              return created;
            });
    registry.providers.add(new WeakReference<>(provider));
  }

  /** How many providers are registered over {@code sessions} and still alive. */
  static int live(WorkingMemorySessions sessions) {
    var registry = BY_SESSIONS.get(sessions);
    return registry == null ? 0 : registry.alive().size();
  }

  private List<MemoryChatMemoryProvider> alive() {
    providers.removeIf(reference -> reference.get() == null);
    return providers.stream().map(WeakReference::get).filter(p -> p != null).toList();
  }

  /** The gate: no busy provider holds {@code turn} back for an invocation still running. */
  private boolean eligible(MemoryScope scope, MemoryMessage turn) {
    for (var provider : List.copyOf(busy)) {
      provider.sweep();
      if (provider.turns().isPending(scope, turn)) {
        return false;
      }
    }
    return true;
  }

  private void gone(MemoryScope scope) {
    for (var provider : alive()) {
      provider.forget(scope);
    }
  }
}
