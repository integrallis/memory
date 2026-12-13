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
package com.integrallis.memory.core;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/** Bounded, expiring previews; an owner is a principal within a tenant, not a credential key. */
public final class PreviewRegistry<T> {
  /** The identity that may inspect or consume a preview. */
  public record Owner(String tenant, String principal) {
    public Owner {
      Objects.requireNonNull(tenant, "tenant");
      Objects.requireNonNull(principal, "principal");
    }
  }

  private record Pending<T>(Owner owner, T value, Instant expiresAt) {}

  private final Clock clock;
  private final Duration ttl;
  private final int totalLimit;
  private final int ownerLimit;
  private final Map<String, Pending<T>> pending = new HashMap<>();

  /** Limits apply independently to the registry and to each owner; no live preview is evicted. */
  public PreviewRegistry(Clock clock, Duration ttl, int totalLimit, int ownerLimit) {
    this.clock = Objects.requireNonNull(clock, "clock");
    this.ttl = Objects.requireNonNull(ttl, "ttl");
    if (ttl.isNegative() || ttl.isZero() || totalLimit < 1 || ownerLimit < 1) {
      throw new IllegalArgumentException("preview lifetime and limits must be positive");
    }
    this.totalLimit = totalLimit;
    this.ownerLimit = ownerLimit;
  }

  /** Refuses expensive preview work early; {@link #put} checks again atomically at insertion. */
  public synchronized void checkCapacity(Owner owner) {
    Objects.requireNonNull(owner, "owner");
    expire();
    if (pending.size() >= totalLimit
        || pending.values().stream().filter(p -> p.owner().equals(owner)).count() >= ownerLimit) {
      throw new CapacityExceededException();
    }
  }

  /** Retains a new host-generated id, refusing capacity or an id already in use. */
  public synchronized void put(String id, Owner owner, T value) {
    Objects.requireNonNull(id, "id");
    Objects.requireNonNull(value, "value");
    checkCapacity(owner);
    if (pending.containsKey(id)) throw new IllegalArgumentException("preview id is already in use");
    pending.put(id, new Pending<>(owner, value, clock.instant().plus(ttl)));
  }

  /** Returns the owner's live preview, or null; another owner cannot observe or consume it. */
  public synchronized T get(String id, Owner owner) {
    expire();
    var found = pending.get(id);
    return found != null && found.owner().equals(owner) ? found.value() : null;
  }

  /** Consumes only the owner's still-live preview checked by the caller, once. */
  public synchronized boolean remove(String id, Owner owner, T expected) {
    expire();
    var found = pending.get(id);
    if (found == null || !found.owner().equals(owner) || !found.value().equals(expected)) {
      return false;
    }
    pending.remove(id);
    return true;
  }

  private void expire() {
    var now = clock.instant();
    pending.values().removeIf(p -> !p.expiresAt().isAfter(now));
  }

  /** The caller must consume a pending preview or wait for expiry before taking another. */
  public static final class CapacityExceededException extends IllegalStateException {
    private static final long serialVersionUID = 1L;

    private CapacityExceededException() {
      super("too many pending forget previews; apply one or wait for expiry");
    }
  }
}
