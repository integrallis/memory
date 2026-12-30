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
package com.integrallis.memory.facade;

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.temporal.TemporalValidity;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Bounded ephemeral grants contain IDs, content hashes and lifecycle state, never source or summary
 * text.
 */
final class ContextWindows {
  private record Caller(Principal principal, MemoryScope scope) {}

  record Version(String contentHash, TemporalValidity validity, boolean validAtIssue) {
    static Version of(MemoryRecord record, Instant now) {
      return new Version(record.contentHash(), record.validity(), record.validity().isValidAt(now));
    }
  }

  record Window(String id, Instant expiresAt, Map<String, Version> versions) {
    Window {
      versions = Map.copyOf(versions);
    }
  }

  private final int maximum;
  private final Duration lifetime;
  private final LinkedHashMap<Caller, Window> windows = new LinkedHashMap<>();

  ContextWindows(int maximum, Duration lifetime) {
    if (maximum < 1
        || maximum > 10000
        || lifetime.isNegative()
        || lifetime.isZero()
        || lifetime.compareTo(Duration.ofHours(1)) > 0)
      throw new IllegalArgumentException("invalid context window bounds");
    this.maximum = maximum;
    this.lifetime = lifetime;
  }

  Memory.ContextWindowLimits limits() {
    return new Memory.ContextWindowLimits(maximum, lifetime);
  }

  synchronized Window issue(
      Principal principal,
      MemoryScope scope,
      String token,
      Map<String, Version> versions,
      Instant now) {
    if (versions.isEmpty() || versions.size() > 1000)
      throw new IllegalArgumentException("a context window needs 1..1000 records");
    prune(now);
    var caller = new Caller(principal, scope);
    windows.remove(caller);
    while (windows.size() >= maximum) windows.pollFirstEntry();
    var window = new Window(token, now.plus(lifetime), versions);
    windows.put(caller, window);
    return window;
  }

  synchronized Optional<Version> expectedVersion(
      Principal principal, MemoryScope scope, String token, String id, Instant now) {
    prune(now);
    var window = windows.get(new Caller(principal, scope));
    if (window == null || !window.id().equals(token)) return Optional.empty();
    return Optional.ofNullable(window.versions().get(id));
  }

  synchronized void clear(Principal principal, MemoryScope scope) {
    windows.remove(new Caller(principal, scope));
  }

  private void prune(Instant now) {
    windows.values().removeIf(w -> !now.isBefore(w.expiresAt()));
  }
}
