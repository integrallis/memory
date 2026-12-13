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
import java.util.Optional;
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
 * @param onBehalfOf the user a service (a connector) or an agent says it acts for, when it names
 *     one (#457, docs/proposals/credential-identity.md section 4.1). Separate from {@code actsFor},
 *     which holds the subject scopes the principal may reach: a connector writing in a channel acts
 *     in that channel's scope on behalf of the person who spoke. Nothing in access decisions reads
 *     it; it says who the request was for
 * @param authorRoles the roles a write by this principal is attributed with (#460,
 *     docs/proposals/credential-identity.md section 7.1 {@code authorRoles}): the roles of the
 *     author its writes record ({@link com.integrallis.memory.api.provenance.Authorship}), which
 *     for a service naming {@code onBehalfOf} are that user's, otherwise its own. Configured role
 *     ladders use them in admission and conflict review (#464); they do not grant record access.
 *     Empty when the identity source gives none
 * @param credentialed whether a credential established this principal (#460): a server resolved it
 *     from a token it issued, rather than a request or a host application naming it. A write by a
 *     principal that is not is recorded as {@code authorAsserted}, so it is never mistaken for one
 *     a credential vouched for
 */
public record Principal(
    String id,
    PrincipalType type,
    String tenantId,
    Set<String> actsFor,
    Sensitivity clearance,
    Optional<String> onBehalfOf,
    Set<String> authorRoles,
    boolean credentialed) {

  public Principal {
    requireText(id, "id");
    Objects.requireNonNull(type, "type");
    requireText(tenantId, "tenantId");
    actsFor = Set.copyOf(actsFor);
    Objects.requireNonNull(clearance, "clearance");
    Objects.requireNonNull(onBehalfOf, "onBehalfOf");
    onBehalfOf.ifPresent(user -> requireText(user, "onBehalfOf"));
    authorRoles = Set.copyOf(authorRoles);
    // Authorship stores these as comma-separated names. A single name containing a comma must
    // never become several roles, potentially including a more privileged one, when read back.
    if (authorRoles.stream().anyMatch(role -> role.isBlank() || role.contains(","))) {
      throw new IllegalArgumentException("author roles must be nonempty names without commas");
    }
  }

  /** A principal named, not credentialed, with no roles: the shape every principal had before. */
  public Principal(
      String id,
      PrincipalType type,
      String tenantId,
      Set<String> actsFor,
      Sensitivity clearance,
      Optional<String> onBehalfOf) {
    this(id, type, tenantId, actsFor, clearance, onBehalfOf, Set.of(), false);
  }

  /** A principal acting on behalf of no one but itself and the scopes it lists. */
  public Principal(
      String id, PrincipalType type, String tenantId, Set<String> actsFor, Sensitivity clearance) {
    this(id, type, tenantId, actsFor, clearance, Optional.empty());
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
    return new Principal(
        id, type, tenantId, actsFor, newClearance, onBehalfOf, authorRoles, credentialed);
  }

  /** This principal, acting on behalf of {@code user}. */
  public Principal withOnBehalfOf(String user) {
    return new Principal(
        id, type, tenantId, actsFor, clearance, Optional.of(user), authorRoles, credentialed);
  }

  /**
   * This principal as a credential established it (#460), its writes attributed with {@code roles}.
   */
  public Principal credentialed(Set<String> roles) {
    return new Principal(id, type, tenantId, actsFor, clearance, onBehalfOf, roles, true);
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
