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
package com.integrallis.memory.server.access;

import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.security.PrincipalType;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;

/**
 * A request's identity fields, narrowed against its credential (#458 S1,
 * docs/proposals/credential-identity.md sections 4.2 step 2 and 4.3). The one place a route's
 * {@link Principal} is made: every controller asks this for its tenant, its principal and its
 * agent, and {@code RoutePrincipalConformanceTest} refuses a principal minted anywhere else on a
 * route.
 *
 * <p>Under the bootstrap token ({@link CallerBinding#ASSERTED}) every method answers exactly what
 * the controllers computed before S1: the request names the principal. Under a credential:
 *
 * <ul>
 *   <li>{@code namespace} must be one of the credential's tenants; none named means its only
 *       tenant, and is a 400 when it holds several;
 *   <li>{@code userId} names the partition, never the principal: the principal's own id, or one its
 *       {@code partitions} allow (closed by default, owner decision D2);
 *   <li>{@code agentId}: an AGENT credential is always its own agent, named or not; any other
 *       credential may name only an agent in its {@code agents};
 *   <li>{@code source} must be in {@code sources}; none named means the principal's own id;
 *   <li>{@code authority} must be in {@code authorities}.
 * </ul>
 *
 * <p>{@code scope} names the partition and {@code userId} is its alias (#457 S2, {@link
 * IdentityFields}); the routes receive the partition either names as their {@code userId}. {@code
 * actingFor} is taken only from a service credential, and only for a user its {@code actsFor}
 * lists; it becomes the principal's {@code onBehalfOf} ({@link #actingFor}).
 *
 * <p>A field that would widen the credential is {@link IdentityRefused} (403) and names nothing it
 * found; whether a partition exists is never looked at. A request field naming an author is refused
 * on every route already (unknown body fields are a 400, #471).
 *
 * <p>Handlers reach the current request's identity with {@link #current()}; a handler may also take
 * it as a parameter annotated {@link Caller}.
 */
public final class RequestIdentity {

  /** The namespace a request without one is stored under, under asserted identity. */
  public static final String DEFAULT_NAMESPACE = "default";

  /**
   * The tool catalog's and the projection's callers on the server's routes: the current request's
   * identity, so {@code /memories/tools/{name}} and {@code /projection} narrow a call's {@code
   * userId} and {@code agentId} exactly as the REST fields are narrowed.
   */
  public static final com.integrallis.memory.mcp.ToolCallers TOOLS =
      new com.integrallis.memory.mcp.ToolCallers() {
        @Override
        public Principal principal(String tenant, String userId, String agentId) {
          return current().principal(tenant, userId, agentId);
        }

        @Override
        public String agent(String agentId) {
          var agent = current().agent(agentId);
          return agent == null ? "" : agent;
        }

        @Override
        public String tenant(String configured) {
          return current().toolTenant(configured);
        }
      };

  /**
   * How many principals resolvers are in force ({@link IdentityResolver#principals}). While any is,
   * a call outside any HTTP request is refused rather than served as asserted, so nothing in such a
   * server reaches a route's principal without a credential. A count, so closing one of two
   * resolvers does not lift the refusal for the other.
   */
  private static final java.util.concurrent.atomic.AtomicInteger PRINCIPALS_IN_FORCE =
      new java.util.concurrent.atomic.AtomicInteger();

  /** A principals resolver came into force. */
  static void principalsInForce() {
    PRINCIPALS_IN_FORCE.incrementAndGet();
  }

  /** A principals resolver closed; called once per resolver. */
  static void principalsClosed() {
    PRINCIPALS_IN_FORCE.updateAndGet(n -> Math.max(0, n - 1));
  }

  private final CallerBinding binding;

  public RequestIdentity(CallerBinding binding) {
    this.binding = Objects.requireNonNull(binding, "binding");
  }

  /**
   * The identity of the request this thread is serving.
   *
   * <p>Outside any HTTP request (a controller called in-process, as a test or an embedding
   * application does) there is no credential, so the caller is the host application and identity is
   * asserted, as on the library (proposal section 10.1). Inside a request that carries no binding
   * the answer is a refusal: only {@link ApiTokenFilter} puts one there, and a request it did not
   * resolve must not be served as asserted.
   *
   * @throws IdentityRefused inside a request without a binding
   */
  public static RequestIdentity current() {
    return new RequestIdentity(currentBinding());
  }

  /** The binding {@link #current()} wraps; see there. */
  private static CallerBinding currentBinding() {
    var attributes = RequestContextHolder.getRequestAttributes();
    if (attributes == null) {
      if (PRINCIPALS_IN_FORCE.get() > 0) {
        throw new IdentityRefused(
            "no request, and identity comes from credentials (memory.server.auth=principals)");
      }
      return CallerBinding.ASSERTED;
    }
    var binding = attributes.getAttribute(CallerBinding.ATTRIBUTE, RequestAttributes.SCOPE_REQUEST);
    if (binding instanceof CallerBinding resolved) {
      return resolved;
    }
    throw new IdentityRefused("this request carries no resolved credential");
  }

  /**
   * Refuses a segment the current request's credential does not reach: its tenant and partition,
   * checked as {@link #tenant} and {@link #requirePartition} check them. For a route that acts as
   * someone other than the caller (an operator route, which acts as the approver its own authority
   * established) and so asks this for no principal.
   */
  public static void requireSegment(String tenant, String partition) {
    var binding = currentBinding();
    requireTenant(binding, tenant);
    requirePartition(binding, partition);
  }

  private static void requireTenant(CallerBinding binding, String tenant) {
    if (!binding.asserted() && !CallerBinding.allows(binding.tenants(), tenant)) {
      throw new IdentityRefused("this credential does not reach namespace '" + tenant + "'");
    }
  }

  private static void requirePartition(CallerBinding binding, String partition) {
    if (binding.asserted() || partition == null || partition.isBlank()) {
      return;
    }
    if (!partition.equals(binding.principal().orElseThrow())
        && !binding.allowsPartition(partition)) {
      throw new IdentityRefused("this credential does not reach that partition");
    }
  }

  /** The credential's binding. */
  public CallerBinding binding() {
    return binding;
  }

  /** Whether the request's fields name the principal (the bootstrap token). */
  public boolean asserted() {
    return binding.asserted();
  }

  /**
   * The tenant a request's {@code namespace} names.
   *
   * @param namespace the field as sent; null or blank when absent
   * @throws IdentityRefused for a tenant outside the credential's
   * @throws IllegalArgumentException when none is named and the credential holds several
   */
  public String tenant(String namespace) {
    var named = namespace == null || namespace.isBlank() ? null : namespace;
    if (binding.asserted()) {
      return named == null ? DEFAULT_NAMESPACE : named;
    }
    if (named == null) {
      if (binding.tenants().size() != 1 || binding.tenants().contains(CallerBinding.ANY)) {
        throw new IllegalArgumentException(
            "namespace is required: this credential reaches "
                + binding.tenants().size()
                + " tenants");
      }
      return binding.tenants().iterator().next();
    }
    requireTenant(binding, named);
    return named;
  }

  /**
   * The tenant the tool catalog acts in (proposal section 4.4: the tenant comes from the binding).
   * Under asserted identity, the server's configured {@code memory.server.tenant}; under a
   * credential, its one tenant, or the configured one when it holds several and that is among them.
   *
   * @throws IllegalArgumentException when a credential holds several tenants, none the configured
   */
  public String toolTenant(String configured) {
    if (binding.asserted()) {
      return configured;
    }
    var named = binding.tenants().stream().filter(t -> !t.equals(CallerBinding.ANY)).toList();
    if (named.size() == 1 && !binding.tenants().contains(CallerBinding.ANY)) {
      return named.getFirst();
    }
    if (CallerBinding.allows(binding.tenants(), configured)) {
      return configured;
    }
    throw new IllegalArgumentException(
        "this credential reaches several tenants and the tool catalog acts in one; none is the"
            + " server's memory.server.tenant ("
            + configured
            + ")");
  }

  /**
   * The agent a request acts through: under a credential, an AGENT credential's own id whether or
   * not the request names it; otherwise the named agent, or null for none.
   *
   * @param agentId the field as sent; null or blank when absent
   * @throws IdentityRefused for an agent the credential was not given
   */
  public String agent(String agentId) {
    var named = agentId == null || agentId.isBlank() ? null : agentId;
    if (binding.asserted()) {
      return agentId;
    }
    var own = binding.principal().orElseThrow();
    if (binding.type() == PrincipalType.AGENT) {
      if (named != null && !named.equals(own)) {
        throw new IdentityRefused("an agent credential acts as its own agent only");
      }
      return own;
    }
    if (named != null && !CallerBinding.allows(binding.agents(), named)) {
      throw new IdentityRefused("this credential may not act through agent '" + named + "'");
    }
    return named;
  }

  /**
   * Refuses a partition the credential does not reach: under a credential, the principal's own id
   * or one its {@code partitions} allow.
   *
   * @param partition the request's {@code userId} (or {@code subjectId})
   * @throws IdentityRefused for a partition outside the credential's
   */
  public void requirePartition(String partition) {
    requirePartition(binding, partition);
  }

  /**
   * Checks the request's {@code actingFor} against the credential and keeps it for {@link
   * #principal}, which carries it as {@code onBehalfOf}. Called where the field is read ({@code
   * BodyFieldsAdvice}, {@code QueryParametersGate}), so it is checked on every route that takes it,
   * whether or not that route goes on to build a principal.
   *
   * <p>Under asserted identity the request names the user, as it names every other identity, and
   * nothing is checked. Under a credential only a SERVICE credential acts for a user, and only for
   * one its {@code actsFor} lists.
   *
   * @param named the field as sent; null or blank when absent, which keeps nothing
   * @throws IdentityRefused for a credential that is not a service, or a user it may not act for
   * @throws IdentityFields.Conflict when the request already named a different user
   */
  public void actingFor(String named) {
    if (named == null || named.isBlank()) {
      return;
    }
    if (!binding.asserted()) {
      if (binding.type() != PrincipalType.SERVICE) {
        throw new IdentityRefused("only a service credential may name actingFor");
      }
      if (!CallerBinding.allows(binding.actsFor(), named)) {
        throw new IdentityRefused("this credential may not act for that user");
      }
    }
    var attributes = RequestContextHolder.getRequestAttributes();
    if (attributes == null) {
      return;
    }
    var earlier =
        attributes.getAttribute(
            IdentityFields.ACTING_FOR_ATTRIBUTE, RequestAttributes.SCOPE_REQUEST);
    if (earlier != null && !earlier.equals(named)) {
      throw new IdentityFields.Conflict("actingFor is named twice with different values");
    }
    attributes.setAttribute(
        IdentityFields.ACTING_FOR_ATTRIBUTE, named, RequestAttributes.SCOPE_REQUEST);
  }

  /** The {@code actingFor} {@link #actingFor} checked on this request, if any. */
  private static Optional<String> checkedActingFor() {
    var attributes = RequestContextHolder.getRequestAttributes();
    if (attributes == null) {
      return Optional.empty();
    }
    return Optional.ofNullable(
            attributes.getAttribute(
                IdentityFields.ACTING_FOR_ATTRIBUTE, RequestAttributes.SCOPE_REQUEST))
        .map(String.class::cast);
  }

  /**
   * Who a request acts as. Under asserted identity, the user its {@code userId} names, or the agent
   * its {@code agentId} names acting for that user, as every route built it before S1. Under a
   * credential, the credential's principal, acting for the partition the request names, through the
   * agent {@link #agent} allows. Either way it acts on behalf of the user the request's {@code
   * actingFor} named, when it named one ({@link #actingFor}).
   *
   * @param tenant the tenant {@link #tenant} answered
   * @param userId the partition the request names
   * @param agentId the agent the request names, null or blank for none
   * @throws IdentityRefused when any of them widens the credential
   * @throws IllegalArgumentException when {@code userId} is blank
   */
  public Principal principal(String tenant, String userId, String agentId) {
    var principal = unattributed(tenant, userId, agentId);
    return checkedActingFor().map(principal::withOnBehalfOf).orElse(principal);
  }

  private Principal unattributed(String tenant, String userId, String agentId) {
    if (binding.asserted()) {
      return agentId == null || agentId.isBlank()
          ? Principal.user(userId, tenant)
          : Principal.agent(agentId, tenant, userId);
    }
    if (userId == null || userId.isBlank()) {
      throw new IllegalArgumentException("userId is required");
    }
    requireTenant(binding, tenant);
    requirePartition(binding, userId);
    var agent = agent(agentId);
    var own = binding.principal().orElseThrow();
    if (agent != null && !agent.equals(own)) {
      // A delegated agent of a user or service credential: the agent, for the partition.
      return Principal.agent(agent, tenant, userId).withClearance(binding.clearance());
    }
    // The credential's own principal, acting for the partition the request names. Its own id is
    // always implied; the partition is added so a partition its allowlist names is its to act for.
    return new Principal(own, binding.type(), tenant, Set.of(userId), binding.clearance());
  }

  /**
   * The trust source a write names, checked against the credential.
   *
   * @param named the request's {@code source}, empty when absent
   * @param userId the partition, the default source under asserted identity
   * @return the source the write is keyed on when none is named: the partition under asserted
   *     identity (as before S1), the principal's own id under a credential
   * @throws IdentityRefused for a source the credential does not list
   */
  public String source(Optional<String> named, String userId) {
    if (binding.asserted()) {
      return userId;
    }
    var own = binding.principal().orElseThrow();
    if (named.isPresent()
        && !named.get().equals(own)
        && !CallerBinding.allows(binding.sources(), named.get())) {
      throw new IdentityRefused("this credential may not write as source '" + named.get() + "'");
    }
    return own;
  }

  /**
   * The write authority a request claims, checked against the credential.
   *
   * @throws IdentityRefused for an authority the credential does not list
   */
  public WriteAuthority authority(WriteAuthority claimed) {
    if (!binding.asserted() && !CallerBinding.allows(binding.authorities(), claimed.name())) {
      throw new IdentityRefused("this credential may not write with authority " + claimed.name());
    }
    return claimed;
  }
}
