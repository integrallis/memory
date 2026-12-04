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
package com.integrallis.memory.api.security;

import java.util.Objects;
import java.util.Set;

/**
 * Who is asking.
 *
 * <p>Framework-neutral on purpose: Spring Security's {@code Authentication}, a JWT, or an MCP
 * session identity all map onto this at the adapter layer, and the engine's access decisions never
 * depend on which framework produced it.
 *
 * <p>An agent acting for a user carries that user's subject in {@link #actsFor}: the agent's own
 * identity stays distinct (for audit), while access decisions treat it as working on the subject's
 * behalf.
 *
 * @param id the principal's own identity
 * @param type what kind of caller this is
 * @param tenantId the tenant this principal belongs to — the hard isolation boundary
 * @param actsFor subject scopes this principal may act for (its own id is always implied)
 * @param clearance the highest sensitivity this principal may read
 */
public record Principal(
    String id, PrincipalType type, String tenantId, Set<String> actsFor, Sensitivity clearance) {

  public Principal {
    requireText(id, "id");
    Objects.requireNonNull(type, "type");
    requireText(tenantId, "tenantId");
    actsFor = Set.copyOf(actsFor);
    Objects.requireNonNull(clearance, "clearance");
  }

  /** A user acting for themselves, with the default clearance. */
  public static Principal user(String id, String tenantId) {
    return new Principal(id, PrincipalType.USER, tenantId, Set.of(), Sensitivity.INTERNAL);
  }

  /** An agent acting on behalf of a subject. */
  public static Principal agent(String id, String tenantId, String subjectId) {
    return new Principal(
        id, PrincipalType.AGENT, tenantId, Set.of(subjectId), Sensitivity.INTERNAL);
  }

  /**
   * A service the deployment credentialed (a verifier, a connector), acting for one subject: the
   * principal a route acts as when a credential, not the request, says who is acting.
   */
  public static Principal service(String id, String tenantId, String subjectId) {
    return new Principal(
        id, PrincipalType.SERVICE, tenantId, Set.of(subjectId), Sensitivity.INTERNAL);
  }

  public Principal withClearance(Sensitivity newClearance) {
    return new Principal(id, type, tenantId, actsFor, newClearance);
  }

  /** Whether this principal works on behalf of {@code subjectId}; its own id always qualifies. */
  public boolean canActFor(String subjectId) {
    return id.equals(subjectId) || actsFor.contains(subjectId);
  }

  private static void requireText(String value, String name) {
    if (value == null || value.isBlank()) {
      throw new IllegalArgumentException(name + " must not be blank");
    }
  }
}
