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
package com.integrallis.memory.server.api;

import com.integrallis.memory.api.temporal.EventPreview;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/** Bounded, expiring, one-shot event plans, owned by a credential principal within one tenant. */
final class EventPreviews {
  static final int MAX_TOTAL = 128;
  static final int MAX_PER_OWNER = 8;
  static final Duration TTL = Duration.ofMinutes(10);

  record Owner(String tenant, String principal) {}

  record Pending(Owner owner, String agent, EventPreview plan, Instant expiresAt) {}

  private final Clock clock;
  private final Map<String, Pending> pending = new HashMap<>();

  EventPreviews(Clock clock) {
    this.clock = clock;
  }

  synchronized String retain(Owner owner, String agent, EventPreview plan) {
    expire();
    if (pending.size() >= MAX_TOTAL
        || pending.values().stream().filter(p -> p.owner().equals(owner)).count()
            >= MAX_PER_OWNER) {
      throw new CapacityExceeded();
    }
    var id = UUID.randomUUID().toString();
    pending.put(id, new Pending(owner, agent, plan, clock.instant().plus(TTL)));
    return id;
  }

  /** A wrong owner cannot observe or consume another owner's plan. */
  synchronized Pending take(String id, Owner owner) {
    expire();
    var found = pending.get(id);
    if (found == null || !found.owner().equals(owner)) throw new Unavailable();
    pending.remove(id);
    return found;
  }

  private void expire() {
    var now = clock.instant();
    pending.values().removeIf(p -> !p.expiresAt().isAfter(now));
  }

  static final class Unavailable extends RuntimeException {
    private static final long serialVersionUID = 1L;

    Unavailable() {
      super("event preview is unavailable; preview again before applying");
    }
  }

  static final class CapacityExceeded extends RuntimeException {
    private static final long serialVersionUID = 1L;

    CapacityExceeded() {
      super("too many pending event previews; apply one or wait for expiry");
    }
  }
}
