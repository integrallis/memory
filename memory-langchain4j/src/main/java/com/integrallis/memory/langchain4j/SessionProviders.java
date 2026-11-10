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
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The {@link MemoryChatMemoryProvider}s built over one {@link WorkingMemorySessions} (#349): one
 * extraction gate and one session-gone callback per sessions instance. The registry is kept inside
 * the sessions instance ({@link WorkingMemorySessions#extension}), so it, its providers and the
 * sessions are collected together once the application drops them all. It starts no thread.
 *
 * <p>An idle provider is held weakly, so building providers per request or per tenant adds no gate
 * and a dropped one is collected. A provider with an invocation that has claimed its question and
 * is neither settled nor forgotten is held strongly ({@link #hold}), indexed by the conversations
 * it may hold turns of: its question must still be decided and its turns released. Sweeps run at
 * every extraction pass and every chat-memory operation of any provider over the sessions, and when
 * the application schedules them ({@link MemoryChatMemoryProvider#sweep()}, {@link
 * MemoryChatMemoryProvider#sweepEvery}); every sweep catches and logs a failure of one provider and
 * carries on with the next.
 */
final class SessionProviders {

  private static final System.Logger LOG = System.getLogger(SessionProviders.class.getName());

  private final List<WeakReference<MemoryChatMemoryProvider>> providers =
      new CopyOnWriteArrayList<>();

  /** Providers with an invocation not yet settled or forgotten, held strongly. */
  private final Set<MemoryChatMemoryProvider> busy = ConcurrentHashMap.newKeySet();

  /** The busy providers by the conversations they may hold turns of: what the gate asks. */
  private final ConcurrentHashMap<MemoryScope, Set<MemoryChatMemoryProvider>> byScope =
      new ConcurrentHashMap<>();

  private final AtomicBoolean installed = new AtomicBoolean();

  /** Sweeps of the busy providers run, and providers the gate asked about a turn: for tests. */
  private final java.util.concurrent.atomic.AtomicLong sweeps =
      new java.util.concurrent.atomic.AtomicLong();

  private final java.util.concurrent.atomic.AtomicLong consulted =
      new java.util.concurrent.atomic.AtomicLong();

  private SessionProviders() {}

  /** The registry of {@code sessions}, its gate and callback installed once. */
  private static SessionProviders of(WorkingMemorySessions sessions) {
    var registry = sessions.extension(SessionProviders.class, SessionProviders::new);
    if (registry.installed.compareAndSet(false, true)) {
      // Side effects only once this registry is the one the sessions instance keeps.
      sessions.addExtractionGate(
          new WorkingMemorySessions.ExtractionGate() {
            @Override
            public void beforePass(MemoryScope session) {
              registry.sweep();
            }

            @Override
            public boolean eligible(MemoryScope session, MemoryMessage turn) {
              return registry.eligible(session, turn);
            }
          });
      sessions.onSessionGone(registry::gone);
      sessions.registerTurnData(ToolCalls.PREFIX);
      sessions.registerTurnData(ContentParts.PREFIX);
    }
    return registry;
  }

  /** Registers {@code provider} with its sessions' one gate and callback, creating them once. */
  static void register(MemoryChatMemoryProvider provider, WorkingMemorySessions sessions) {
    of(sessions).providers.add(new WeakReference<>(provider));
  }

  /** {@code provider} may now hold turns of {@code scope}: held strongly and indexed. */
  static void hold(MemoryChatMemoryProvider provider, MemoryScope scope) {
    var registry = of(provider.sessions());
    registry.busy.add(provider);
    registry.byScope.computeIfAbsent(scope, key -> ConcurrentHashMap.newKeySet()).add(provider);
  }

  /** Re-indexes {@code provider} to {@code scopes}; released when it holds turns of none. */
  static void reindex(MemoryChatMemoryProvider provider, Set<MemoryScope> scopes) {
    var registry = of(provider.sessions());
    for (var entry : registry.byScope.entrySet()) {
      if (!scopes.contains(entry.getKey())) {
        entry.getValue().remove(provider);
        if (entry.getValue().isEmpty()) {
          registry.byScope.remove(entry.getKey(), entry.getValue());
        }
      }
    }
    if (scopes.isEmpty()) {
      registry.busy.remove(provider);
    }
  }

  /** How many providers over {@code sessions} are registered and still alive. */
  static int live(WorkingMemorySessions sessions) {
    return of(sessions).alive().size();
  }

  /** How many providers over {@code sessions} have an invocation not yet settled or forgotten. */
  static int busy(WorkingMemorySessions sessions) {
    return of(sessions).busy.size();
  }

  /** Sweeps every busy provider over {@code sessions}, each at most once a second. */
  static void sweepAll(WorkingMemorySessions sessions) {
    try {
      of(sessions).sweep();
    } catch (Throwable failure) {
      LOG.log(System.Logger.Level.WARNING, "sweep failed (#349)", failure);
    }
  }

  /** How many sweeps over the busy providers ran, and how many providers the gate consulted. */
  static long[] work(WorkingMemorySessions sessions) {
    var registry = of(sessions);
    return new long[] {registry.sweeps.get(), registry.consulted.get()};
  }

  private void sweep() {
    sweeps.incrementAndGet();
    for (var provider : List.copyOf(busy)) {
      try {
        provider.sweepOwn();
      } catch (Throwable failure) {
        LOG.log(System.Logger.Level.WARNING, "sweeping a provider failed (#349)", failure);
      }
    }
  }

  private List<MemoryChatMemoryProvider> alive() {
    providers.removeIf(reference -> reference.get() == null);
    return providers.stream().map(WeakReference::get).filter(p -> p != null).toList();
  }

  /** The gate: no provider holding turns of {@code scope} holds {@code turn} back. */
  private boolean eligible(MemoryScope scope, MemoryMessage turn) {
    var holding = byScope.get(scope);
    if (holding == null) {
      return true;
    }
    for (var provider : holding) {
      consulted.incrementAndGet();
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
