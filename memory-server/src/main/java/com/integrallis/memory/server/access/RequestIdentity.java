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

import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.security.PrincipalType;
import com.integrallis.memory.security.PartitionAcl;
import com.integrallis.memory.security.PartitionAcls;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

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
 *       {@code partitions} allow, and then only through membership ({@link #requirePartition});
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

  /**
   * The request attribute {@link ApiTokenFilter} puts the deployment's {@link PartitionAcls} under
   * (#459 S3). A request without it is gated as though no partition had an ACL, the closed default.
   */
  public static final String ACLS_ATTRIBUTE = PartitionAcls.class.getName();

  /**
   * The request attribute {@link ApiTokenFilter} puts the principals file under (#460): where the
   * roles of the user a connector acts for are read, for the {@code authorRoles} its write is
   * stamped with. Absent under the bootstrap token.
   */
  public static final String PRINCIPALS_ATTRIBUTE = PrincipalsFile.class.getName();

  /**
   * The capability under which a service's ingestion attributes a message to its speaker whatever
   * its membership. It admits only the {@link Access#INGEST} routes, and the answer to a request it
   * admitted carries nothing of the partition ({@link #admittedOnlyByIngest}).
   */
  public static final String INGEST = "ingest";

  /** What a request does to the partitions it names, for the membership gate. */
  public enum Access {
    /** Reads: a {@code READER} may. */
    READ,
    /** Writes other than ingestion: a {@code READER} may not, and {@code ingest} admits none. */
    WRITE,
    /**
     * Ingestion: storing a memory ({@code POST /api/v1/memories}) or appending a session turn
     * ({@code POST /api/v1/sessions/{id}/messages}). A write, and the only one {@code ingest}
     * admits for a non-member.
     */
    INGEST
  }

  /** The request attribute a surface sets to say what the current call does ({@link #declare}). */
  private static final String ACCESS_ATTRIBUTE = Access.class.getName();

  /** The request attribute set when only {@value #INGEST} admitted a partition on this request. */
  private static final String INGEST_ONLY_ATTRIBUTE = Access.class.getName() + ".ingestOnly";

  /** The handler patterns of the ingestion routes. */
  static final Set<String> INGEST_ROUTES =
      Set.of("/api/v1/memories", "/api/v1/sessions/{sessionId}/messages");

  /**
   * The {@code POST} routes that only read (#459 S3): a {@code READER} may call them. Every other
   * {@code POST}, {@code PUT}, {@code PATCH} and {@code DELETE} counts as a write, so a route added
   * later is refused to a reader until it is listed here, never admitted by omission.
   */
  static final Set<String> READ_ONLY_POSTS =
      Set.of(
          "/api/v1/memories/search",
          "/api/v1/memories/search/explain",
          "/api/v1/memories/search/replay",
          "/api/v1/memories/context",
          "/api/v1/memories/context/tiered",
          "/api/v1/memories/context/expand",
          "/api/v1/memories/walk",
          "/api/v1/memories/forget/preview",
          "/api/v1/memories/task-revert/preview");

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
    requirePartition(binding, tenant, partition);
  }

  private static void requireTenant(CallerBinding binding, String tenant) {
    if (!binding.asserted() && !CallerBinding.allows(binding.tenants(), tenant)) {
      throw new IdentityRefused("this credential does not reach namespace '" + tenant + "'");
    }
  }

  /**
   * The partition gate (proposal sections 4.2 step 3, 6.3 and 6.4; #459 S3). Under asserted
   * identity nothing is checked and ACLs are not consulted, as before. Under a credential both must
   * pass:
   *
   * <ol>
   *   <li>the binding's allowlist: the principal's own id, or one its {@code partitions} allow;
   *   <li>membership of the <em>effective</em> principal: the user a service names in {@code
   *       actingFor} (the intersection of section 3.3), otherwise the credential's own principal (a
   *       user credential naming one of its agents stays that user). When the partition has an ACL,
   *       the effective principal needs a role on it, by id, by one of the credential's groups (its
   *       own principal only), or as the implicit owner of a {@code PERSON} partition named after
   *       it; a {@code READER}'s writes are refused. When it has none (owner decision D2), it is
   *       reachable only by the principal it is named after and by a service acting as itself,
   *       whose allowlist step 1 already checked.
   * </ol>
   *
   * <p>The one exception is a service holding {@value #INGEST} on a write, which attributes a
   * message to its speaker whether or not the speaker is a member, and never reads. A refusal is
   * the same 403 whether or not the partition exists or has an ACL.
   */
  private static void requirePartition(CallerBinding binding, String tenant, String partition) {
    if (binding.asserted() || partition == null || partition.isBlank()) {
      return;
    }
    var own = binding.principal().orElseThrow();
    if (!partition.equals(own) && !binding.allowsPartition(partition)) {
      throw new IdentityRefused("this credential does not reach that partition");
    }
    var service = binding.type() == PrincipalType.SERVICE;
    var actingFor = service ? checkedActingFor() : Optional.<String>empty();
    var effective = actingFor.orElse(own);
    var access = currentAccess();
    var acl = currentAcls().find(MemoryScope.of(tenant, partition));
    boolean admitted;
    if (acl.isPresent()) {
      var groups = effective.equals(own) ? binding.groups() : Set.<String>of();
      var role = acl.get().roleOf(partition, effective, groups);
      admitted = role.isPresent() && (access == Access.READ || role.get().mayWrite());
    } else {
      admitted = partition.equals(effective) || (service && actingFor.isEmpty());
    }
    if (admitted) {
      return;
    }
    if (service
        && access == Access.INGEST
        && CallerBinding.allows(binding.capabilities(), INGEST)) {
      markIngestOnly();
      return;
    }
    throw new IdentityRefused("this credential does not reach that partition");
  }

  /**
   * Says what the current call does, for a surface whose route does not: the tool catalog, where
   * one route runs reads and writes alike (REST {@code /memories/tools/{name}} and MCP). Lasts for
   * the rest of the request, or until declared again.
   */
  public static void declare(Access access) {
    var attributes = RequestContextHolder.getRequestAttributes();
    if (attributes != null) {
      attributes.setAttribute(ACCESS_ATTRIBUTE, access, RequestAttributes.SCOPE_REQUEST);
    }
  }

  /**
   * Whether only {@value #INGEST} admitted a partition on the current request: its caller is not a
   * member, so the answer must carry nothing of the partition.
   */
  public static boolean admittedOnlyByIngest() {
    var attributes = RequestContextHolder.getRequestAttributes();
    return attributes != null
        && Boolean.TRUE.equals(
            attributes.getAttribute(INGEST_ONLY_ATTRIBUTE, RequestAttributes.SCOPE_REQUEST));
  }

  private static void markIngestOnly() {
    var attributes = RequestContextHolder.getRequestAttributes();
    if (attributes != null) {
      attributes.setAttribute(INGEST_ONLY_ATTRIBUTE, Boolean.TRUE, RequestAttributes.SCOPE_REQUEST);
    }
  }

  /** The ACLs {@link ApiTokenFilter} put on the current request; none outside one. */
  private static PartitionAcls currentAcls() {
    var attributes = RequestContextHolder.getRequestAttributes();
    var acls =
        attributes == null
            ? null
            : attributes.getAttribute(ACLS_ATTRIBUTE, RequestAttributes.SCOPE_REQUEST);
    return acls instanceof PartitionAcls held ? held : NO_ACLS;
  }

  private static final PartitionAcls NO_ACLS = new PartitionAcls();

  /**
   * What the current request does: what a surface {@linkplain #declare declared}, otherwise {@code
   * GET} and {@code HEAD} read, a {@code POST} by its handler pattern: the {@link #READ_ONLY_POSTS}
   * read, the {@link #INGEST_ROUTES} ingest, and anything else writes. Outside a servlet request, a
   * write, so nothing is admitted as a read or as ingestion by default.
   */
  private static Access currentAccess() {
    var attributes = RequestContextHolder.getRequestAttributes();
    if (attributes != null
        && attributes.getAttribute(ACCESS_ATTRIBUTE, RequestAttributes.SCOPE_REQUEST)
            instanceof Access declared) {
      return declared;
    }
    if (!(attributes instanceof ServletRequestAttributes servlet)) {
      return Access.WRITE;
    }
    var request = servlet.getRequest();
    var method = request.getMethod();
    if ("GET".equals(method) || "HEAD".equals(method)) {
      return Access.READ;
    }
    if (!"POST".equals(method)) {
      return Access.WRITE;
    }
    // The pattern of the handler Spring chose, never the request's path: a path that normalises
    // to an ingestion route's (POST /memories/tools/..) is classified by the route that serves it.
    var pattern =
        request.getAttribute(
            org.springframework.web.servlet.HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
    if (!(pattern instanceof String matched)) {
      return Access.WRITE;
    }
    if (READ_ONLY_POSTS.contains(matched)) {
      return Access.READ;
    }
    if (INGEST_ROUTES.contains(matched)) {
      return Access.INGEST;
    }
    return Access.WRITE;
  }

  /** The capability that administers the ACLs of every partition a credential reaches. */
  public static final String MEMBERSHIP_ADMIN = "membership:admin";

  /**
   * Refuses a caller that may not administer the partition's ACL (proposal section 6.2). Under the
   * bootstrap token every caller may, as on every other route. Under a credential the caller must
   * reach the tenant and the partition (its own id or its {@code partitions} allowlist) and either
   * hold {@value #MEMBERSHIP_ADMIN} or be the partition's {@code OWNER}: by its entry or a group
   * entry, or as the implicit owner of the person's partition named after it (with no ACL, or a
   * {@code PERSON} one).
   *
   * @throws IdentityRefused for any other caller, alike whether or not the partition exists
   */
  public void requireAdministrator(PartitionAcls acls, String tenant, String partition) {
    if (binding.asserted()) {
      return;
    }
    requireTenant(binding, tenant);
    var own = binding.principal().orElseThrow();
    var reaches = partition.equals(own) || binding.allowsPartition(partition);
    var acl = acls.find(MemoryScope.of(tenant, partition));
    var owner =
        acl.isEmpty()
            ? partition.equals(own)
            : acl.get()
                .roleOf(partition, own, binding.groups())
                .map(PartitionAcl.Role::administers)
                .orElse(false);
    if (!reaches || !(owner || CallerBinding.allows(binding.capabilities(), MEMBERSHIP_ADMIN))) {
      throw new IdentityRefused("this credential does not administer that partition");
    }
  }

  /**
   * The capability a forget by author across every partition of a tenant needs (#460, proposal
   * section 7.4).
   */
  public static final String FORGET_AUTHOR = "forget:author";

  /**
   * Refuses a credential that does not hold {@code capability}. Under the bootstrap token every
   * capability is held, as every route is open to it.
   *
   * @throws IdentityRefused when the credential does not hold it
   */
  public void requireCapability(String capability) {
    if (!binding.asserted() && !CallerBinding.allows(binding.capabilities(), capability)) {
      throw new IdentityRefused("this credential does not hold capability " + capability);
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
   * or one its {@code partitions} allow, and then only through membership (#459 S3; see {@link
   * #requireSegment}).
   *
   * @param tenant the tenant {@link #tenant} answered
   * @param partition the request's {@code userId} (or {@code subjectId})
   * @throws IdentityRefused for a partition outside the credential's
   */
  public void requirePartition(String tenant, String partition) {
    requirePartition(binding, tenant, partition);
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
    var unattributed = unattributed(tenant, userId, agentId);
    var actingFor = checkedActingFor();
    var principal = actingFor.map(unattributed::withOnBehalfOf).orElse(unattributed);
    if (binding.asserted()) {
      return principal;
    }
    // Established by the credential (#460): its writes are attributed with the author's roles at
    // write time, the acted-for user's own for a service naming one, the credential's for itself,
    // and none for an agent a user or service delegated to, which holds no entry of its own.
    var own = binding.principal().orElseThrow();
    java.util.Set<String> roles;
    if (actingFor.isPresent() && principal.type() != PrincipalType.AGENT) {
      roles = rolesOf(actingFor.get(), tenant);
    } else if (principal.id().equals(own)) {
      roles = binding.roles();
    } else {
      roles = Set.of();
    }
    return principal.credentialed(roles);
  }

  /** The roles {@code user}'s live entries give it in {@code tenant}; none outside a request. */
  private static Set<String> rolesOf(String user, String tenant) {
    var attributes = RequestContextHolder.getRequestAttributes();
    var file =
        attributes == null
            ? null
            : attributes.getAttribute(PRINCIPALS_ATTRIBUTE, RequestAttributes.SCOPE_REQUEST);
    return file instanceof PrincipalsFile principals ? principals.rolesOf(user, tenant) : Set.of();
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
    requirePartition(binding, tenant, userId);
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
