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
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * The {@link MemoryChatMemoryProvider}s built over one {@link WorkingMemorySessions} (#349): one
 * extraction gate and one session-gone callback per sessions instance. The registry is kept inside
 * the sessions instance ({@link WorkingMemorySessions#extension}), so it, its providers and the
 * sessions are collected together once the application drops them all.
 *
 * <p>An idle provider is held weakly, so building providers per request or per tenant adds no gate
 * and a dropped one is collected. A provider with an invocation that has claimed its question and
 * is neither settled nor forgotten is held strongly ({@link #hold}): its question must still be
 * decided and its turns released. Every chat-memory operation of any provider over the sessions
 * sweeps the busy ones, and so does one low-frequency daemon per JVM, which refers to each sessions
 * instance weakly, so a dropped busy provider is decided without any extraction.
 */
final class SessionProviders {

  private static final Object KEY = SessionProviders.class;

  private final List<WeakReference<MemoryChatMemoryProvider>> providers =
      new CopyOnWriteArrayList<>();

  /** Providers with an invocation not yet settled or forgotten, held strongly. */
  private final Set<MemoryChatMemoryProvider> busy = ConcurrentHashMap.newKeySet();

  /** Every registered sessions instance, weakly, for the daemon. */
  private static final List<WeakReference<WorkingMemorySessions>> ALL =
      new CopyOnWriteArrayList<>();

  /** How often the daemon sweeps the busy providers. */
  static final long SWEEP_EVERY_SECONDS = 60;

  private static volatile ScheduledExecutorService daemon;

  private SessionProviders() {}

  private static SessionProviders of(WorkingMemorySessions sessions) {
    return sessions.extension(
        KEY,
        () -> {
          var created = new SessionProviders();
          sessions.addExtractionGate(created::eligible);
          sessions.onSessionGone(created::gone);
          sessions.registerTurnData(ToolCalls.PREFIX);
          sessions.registerTurnData(ContentParts.PREFIX);
          ALL.add(new WeakReference<>(sessions));
          startDaemon();
          return created;
        });
  }

  /** Registers {@code provider} with its sessions' one gate and callback, creating them once. */
  static void register(MemoryChatMemoryProvider provider, WorkingMemorySessions sessions) {
    of(sessions).providers.add(new WeakReference<>(provider));
  }

  static void hold(MemoryChatMemoryProvider provider) {
    of(provider.sessions()).busy.add(provider);
  }

  static void release(MemoryChatMemoryProvider provider) {
    of(provider.sessions()).busy.remove(provider);
  }

  /** How many providers over {@code sessions} are registered and still alive. */
  static int live(WorkingMemorySessions sessions) {
    return of(sessions).alive().size();
  }

  /** How many providers over {@code sessions} have an invocation not yet settled or forgotten. */
  static int busy(WorkingMemorySessions sessions) {
    return of(sessions).busy.size();
  }

  /** Sweeps every busy provider over {@code sessions} (each at most once a second). */
  static void sweepAll(WorkingMemorySessions sessions) {
    of(sessions).sweep();
  }

  private void sweep() {
    for (var provider : List.copyOf(busy)) {
      provider.sweep();
    }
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

  private static void startDaemon() {
    if (daemon != null) {
      return;
    }
    synchronized (SessionProviders.class) {
      if (daemon != null) {
        return;
      }
      var started =
          Executors.newSingleThreadScheduledExecutor(
              runnable -> {
                var thread = new Thread(runnable, "memory-langchain4j-sweeper");
                thread.setDaemon(true);
                return thread;
              });
      started.scheduleWithFixedDelay(
          SessionProviders::sweepEverything,
          SWEEP_EVERY_SECONDS,
          SWEEP_EVERY_SECONDS,
          TimeUnit.SECONDS);
      daemon = started;
    }
  }

  /** The daemon's pass: every live sessions instance's busy providers. */
  static void sweepEverything() {
    ALL.removeIf(reference -> reference.get() == null);
    for (var reference : ALL) {
      var sessions = reference.get();
      if (sessions != null) {
        try {
          sweepAll(sessions);
        } catch (RuntimeException failure) {
          System.getLogger(SessionProviders.class.getName())
              .log(System.Logger.Level.WARNING, "background sweep failed (#349)", failure);
        }
      }
    }
  }
}
