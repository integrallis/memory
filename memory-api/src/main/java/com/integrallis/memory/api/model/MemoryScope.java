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
package com.integrallis.memory.api.model;

import java.util.Objects;
import java.util.Optional;

/**
 * Who a memory belongs to: the tenant and scope that partition it, optionally narrowed to a single
 * agent or session.
 *
 * <p><b>{@code (tenantId, scopeId)} is the segment</b>, and the segment is deliberately one
 * boundary doing several jobs at once — it is the storage prefix, the unit of atomic commit, the
 * ownership and routing key, the unit of cache residency, the data-residency boundary, and the
 * encryption boundary from which erasure is performed. Choosing one key for all of them is what
 * keeps multi-tenancy, residency, erasure, and write coordination from becoming four independent
 * mechanisms.
 *
 * <p>{@code scopeId} is normally the end user; for a team of agents working together it may be a
 * project or fleet. {@code agentId} and {@code sessionId} deliberately do <em>not</em> partition
 * storage — they are filters within a segment. That is what allows two agents serving the same user
 * to share one working set and see each other's memories, rather than reading across partitions.
 *
 * @param tenantId the owning tenant; non-blank
 * @param scopeId the subject the memories are about — usually a user; non-blank
 * @param agentId the agent that produced or may read the memory, if narrowed
 * @param sessionId the session or run the memory belongs to, if narrowed
 */
public record MemoryScope(
    String tenantId, String scopeId, Optional<String> agentId, Optional<String> sessionId) {

  // The ASCII unit separator: will not occur in ordinary identifiers, so a composed segment key
  // cannot be ambiguous across the tenant/scope boundary.
  private static final char SEP = (char) 0x1F;

  public MemoryScope {
    tenantId = requireNonBlank(tenantId, "tenantId");
    scopeId = requireNonBlank(scopeId, "scopeId");
    Objects.requireNonNull(agentId, "agentId");
    Objects.requireNonNull(sessionId, "sessionId");
  }

  /** A scope covering a whole segment, with no agent or session narrowing. */
  public static MemoryScope of(String tenantId, String scopeId) {
    return new MemoryScope(tenantId, scopeId, Optional.empty(), Optional.empty());
  }

  /** Narrows to a single agent, leaving the segment unchanged. */
  public MemoryScope withAgent(String agentId) {
    return new MemoryScope(
        tenantId, scopeId, Optional.of(requireNonBlank(agentId, "agentId")), sessionId);
  }

  /** Narrows to a single session or run, leaving the segment unchanged. */
  public MemoryScope withSession(String sessionId) {
    return new MemoryScope(
        tenantId, scopeId, agentId, Optional.of(requireNonBlank(sessionId, "sessionId")));
  }

  /**
   * The partition identity: the key under which this segment's data is stored, routed, cached, and
   * encrypted. Derived from the tenant and scope only — narrowing to an agent or session never
   * changes it.
   */
  public String segmentKey() {
    return tenantId + SEP + scopeId;
  }

  /**
   * This scope with any agent or session narrowing removed — the segment itself.
   *
   * <p>This is what isolation is enforced at. An agent or session on a scope records <em>who wrote
   * a memory</em>, not who may read it; narrowing reads by agent is an explicit filter a caller
   * opts into, never an automatic consequence of which agent is asking.
   */
  public MemoryScope segment() {
    return agentId.isEmpty() && sessionId.isEmpty() ? this : of(tenantId, scopeId);
  }

  /** Whether {@code other} belongs to the same segment, and so shares storage and routing. */
  public boolean sameSegment(MemoryScope other) {
    Objects.requireNonNull(other, "other");
    return tenantId.equals(other.tenantId) && scopeId.equals(other.scopeId);
  }

  private static String requireNonBlank(String value, String name) {
    Objects.requireNonNull(value, name);
    if (value.isBlank()) {
      throw new IllegalArgumentException(name + " must not be blank");
    }
    // The segment key joins tenant and scope with U+001F, and stores key by it (#317): a control
    // character in any part would make a key parse into the wrong segment.
    for (int i = 0; i < value.length(); i++) {
      if (Character.isISOControl(value.charAt(i))) {
        throw new IllegalArgumentException(name + " must not contain control characters");
      }
    }
    return value;
  }
}
