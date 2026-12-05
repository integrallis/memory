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

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * The credentials that bind raised trust to who presents them (#504 review, owner decision
 * "restrict first"), until credential identity (S1, #458, {@code docs/proposals/credential-
 * identity.md}) binds every request to a principal.
 *
 * <p>The server's bearer token proves only that a caller may use the API: every writer holds it. So
 * nothing that raises how much a memory is believed may rest on it, or on a field of the request. A
 * trust credential is a second secret, sent as {@value #HEADER}, issued by the deployment to one
 * named principal:
 *
 * <ul>
 *   <li>with the {@code source} role, the principal is a trusted ingestion source: a write
 *       presenting it is recorded as that source, at the trust {@code memory.server.trust.*} gives
 *       the principal's id. A request naming a trusted source in its body without that source's
 *       credential is refused.
 *   <li>with the {@code verifier} or {@code operator} role, it may record a verification ({@code
 *       POST /api/v1/audit/verify}), conferring at most the trust {@code memory.server.trust.*}
 *       gives its own id, and vouch at that trust for a review resolution ({@code POST
 *       /api/v1/review/{id}/resolve}, #518), which accepting a candidate over a more trusted
 *       incumbent needs.
 * </ul>
 *
 * <p>Format of {@code memory.server.trust.credentials}: comma-separated entries {@code
 * sha256hex:role[|role...]:tenant:id}, the id last so it may hold {@code :} ({@code slack:priya}).
 * The digest is the lowercase hex SHA-256 of the secret; the secret itself is never configured or
 * logged, and two entries may not share a digest. A tenant other than {@code *} binds the
 * credential to it, and it is refused in any other tenant (#458's binding of a credential to a
 * tenant). This shape is S1's binding ({@code sources}, capabilities, tenants) for the one question
 * it answers now, so S1 can absorb it.
 */
public final class TrustCredentials {

  /** The request header a trust credential is sent in. */
  public static final String HEADER = "X-Trust-Credential";

  /** What a trust credential lets its principal do. */
  public enum Role {
    /** Write as the trusted source named by the credential's id. */
    SOURCE,
    /** Record a verification, conferring at most its own trust. */
    VERIFIER,
    /** The deployment's operator: may record a verification, as a verifier may. */
    OPERATOR;

    static Role parse(String text) {
      try {
        return valueOf(text.strip().toUpperCase(Locale.ROOT));
      } catch (IllegalArgumentException unknown) {
        throw new IllegalArgumentException(
            "trust credential role '" + text.strip() + "' is not source, verifier or operator");
      }
    }
  }

  /**
   * One configured credential: who it is, the tenant it is bound to if any, and what it may do.
   *
   * @param id the principal the credential names: a source id for {@link Role#SOURCE}
   * @param tenant the only tenant it may be used in, or empty for any
   * @param roles what it may do
   */
  public record Binding(String id, Optional<String> tenant, Set<Role> roles) {
    public Binding {
      roles = Set.copyOf(roles);
    }

    /** Whether it may be used in {@code tenantId}. */
    public boolean admits(String tenantId) {
      return tenant.map(t -> t.equals(tenantId)).orElse(true);
    }

    /** Whether it may record a verification. */
    public boolean mayVerify() {
      return roles.contains(Role.VERIFIER) || roles.contains(Role.OPERATOR);
    }

    /** Whether it may write as the source named by its id. */
    public boolean isSource() {
      return roles.contains(Role.SOURCE);
    }
  }

  private record Entry(Binding binding, byte[] digest) {}

  private final List<Entry> entries;

  private TrustCredentials(List<Entry> entries) {
    this.entries = List.copyOf(entries);
  }

  /** No credentials: nothing can raise trust above what a plain writer gets. */
  public static TrustCredentials none() {
    return new TrustCredentials(List.of());
  }

  /**
   * Parses {@code memory.server.trust.credentials}.
   *
   * @throws IllegalArgumentException for a malformed entry, so a credential that would silently
   *     govern nothing refuses to start the server instead
   */
  public static TrustCredentials parse(String spec) {
    if (spec == null || spec.isBlank()) {
      return none();
    }
    var entries = new ArrayList<Entry>();
    var ids = new java.util.HashSet<String>();
    var digests = new java.util.HashSet<String>();
    for (var raw : spec.split(",")) {
      if (raw.isBlank()) {
        continue;
      }
      // The id is last and split off whole, so a source id may itself hold ':' ("slack:priya").
      var parts = raw.strip().split(":", 4);
      if (parts.length != 4 || parts[1].isBlank() || parts[2].isBlank() || parts[3].isBlank()) {
        throw new IllegalArgumentException(
            "trust credential entry is not sha256hex:role[|role...]:tenant|*:id");
      }
      var id = parts[3].strip();
      var tenantPart = parts[2].strip();
      var tenant = tenantPart.equals("*") ? Optional.<String>empty() : Optional.of(tenantPart);
      var hex = parts[0].strip().toLowerCase(Locale.ROOT);
      if (!hex.matches("[0-9a-f]{64}")) {
        throw new IllegalArgumentException(
            "trust credential '" + id + "': the digest is not 64 hex characters of SHA-256");
      }
      var roles = EnumSet.noneOf(Role.class);
      for (var role : parts[1].split("\\|")) {
        roles.add(Role.parse(role));
      }
      if (!ids.add(tenantPart + "/" + id)) {
        throw new IllegalArgumentException("trust credential '" + id + "' is configured twice");
      }
      if (!digests.add(hex)) {
        throw new IllegalArgumentException(
            "trust credential '" + id + "' shares its digest with another entry");
      }
      entries.add(new Entry(new Binding(id, tenant, roles), HexFormat.of().parseHex(hex)));
    }
    return new TrustCredentials(entries);
  }

  /**
   * The binding whose secret was presented, compared in constant time against every entry, or empty
   * for no header, a blank one, or one matching nothing.
   */
  public Optional<Binding> authenticate(String presented) {
    if (presented == null || presented.isBlank() || entries.isEmpty()) {
      return Optional.empty();
    }
    var digest = sha256(presented.strip());
    Binding found = null;
    for (var entry : entries) {
      if (MessageDigest.isEqual(entry.digest(), digest) && found == null) {
        found = entry.binding();
      }
    }
    return Optional.ofNullable(found);
  }

  /** A request refused because it would raise trust without the credential that may (403). */
  public static final class Refused extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public Refused(String message) {
      super(message);
    }
  }

  /**
   * What a write earns: its trust, and the credential that raised it above {@link
   * com.integrallis.memory.api.provenance.Trust#REPORTED}, if one did.
   */
  public record Grant(
      com.integrallis.memory.api.provenance.Trust trust, Optional<String> raisedBy) {

    /**
     * The grant for new text written over a record of trust {@code previous} (#529). A record below
     * {@link com.integrallis.memory.api.provenance.Trust#REPORTED} is held back (an UNTRUSTED
     * source's, kept for review), and rewriting it does not release it: the new version keeps the
     * lower of {@code previous} and this grant, with nothing recorded as raising it. A record at or
     * above REPORTED does not lend its trust to new text, so this grant stands.
     */
    public Grant over(com.integrallis.memory.api.provenance.Trust previous) {
      if (previous.compareTo(com.integrallis.memory.api.provenance.Trust.REPORTED) < 0
          && previous.compareTo(trust) < 0) {
        return new Grant(previous, Optional.empty());
      }
      return this;
    }

    /** Writes the grant into {@code metadata}: the trust, and what raised it when anything did. */
    public void putInto(java.util.Map<String, String> metadata) {
      metadata.put(com.integrallis.memory.api.provenance.Trust.TRUST_KEY, trust.declared());
      metadata.remove(com.integrallis.memory.api.provenance.Trust.RAISED_BY_KEY);
      raisedBy.ifPresent(
          id -> metadata.put(com.integrallis.memory.api.provenance.Trust.RAISED_BY_KEY, id));
    }
  }

  /**
   * The trust a write earns, and the check that it was not borrowed.
   *
   * <p>With a source credential for this tenant, the write is that source's and takes the trust
   * {@code policy} gives the credential's id; a different source named in the request is refused.
   * Otherwise the write is the named source's, or {@code fallbackSource}'s when none is named, and
   * is refused when {@code policy} trusts that source above {@link
   * com.integrallis.memory.api.provenance.Trust#REPORTED}: raising needs the source's credential.
   * Naming a source trusted at or below REPORTED (a distrusted one) is allowed, since it only
   * lowers trust.
   *
   * @param namedSource the source the request names, if any
   * @param fallbackSource the source a write naming none is attributed to
   * @param presented the {@value #HEADER} value, or null
   * @throws Refused when the write would raise trust without the credential that may
   */
  public Grant trustFor(
      com.integrallis.memory.api.provenance.TrustPolicy policy,
      String tenant,
      Optional<String> namedSource,
      String fallbackSource,
      String presented) {
    var binding = present(presented, tenant);
    if (binding.isPresent() && binding.get().isSource()) {
      var id = binding.get().id();
      if (namedSource.isPresent() && !namedSource.get().equals(id)) {
        throw new Refused(
            "the trust credential presented writes as source '"
                + id
                + "', not as the source the request names");
      }
      var level = policy.trustFor(tenant, id);
      return new Grant(
          level,
          level.compareTo(com.integrallis.memory.api.provenance.Trust.REPORTED) > 0
              ? Optional.of(id)
              : Optional.empty());
    }
    var source = namedSource.orElse(fallbackSource);
    var level = policy.trustFor(tenant, source);
    if (level.compareTo(com.integrallis.memory.api.provenance.Trust.REPORTED) > 0) {
      throw new Refused(
          "source '"
              + source
              + "' is trusted by this deployment; writing as it needs its "
              + HEADER);
    }
    return new Grant(level, Optional.empty());
  }

  /**
   * The verifier a {@code POST /api/v1/audit/verify} acts as, and the most trust it may confer.
   *
   * @throws Refused without a credential for this tenant carrying the verifier or operator role, or
   *     when {@code conferred} is above the trust {@code policy} gives the verifier's id
   */
  public Binding verifier(
      com.integrallis.memory.api.provenance.TrustPolicy policy,
      String tenant,
      com.integrallis.memory.api.provenance.Trust conferred,
      String presented) {
    var binding =
        present(presented, tenant)
            .filter(Binding::mayVerify)
            .orElseThrow(
                () ->
                    new Refused(
                        "recording a verification needs a "
                            + HEADER
                            + " with the verifier or operator role"));
    var own = policy.trustFor(tenant, binding.id());
    if (conferred.compareTo(own) > 0) {
      throw new Refused(
          "verifier '"
              + binding.id()
              + "' may confer at most "
              + own.declared()
              + ", its own trust");
    }
    return binding;
  }

  /**
   * Who vouches for a review resolution (#518), and at what trust: a resolution carrying a
   * credential with the verifier or operator role is that credential's, at the trust {@code policy}
   * gives its id; one carrying none vouches for {@link
   * com.integrallis.memory.api.provenance.Trust#REPORTED}, what any writer holding the server token
   * gets. Accepting a conflict's candidate over a more trusted incumbent then needs the vouched
   * trust to reach the incumbent's ({@code MemoryStore.resolve}).
   *
   * @return the reviewer's binding and the trust it vouches at, or empty when none was presented
   * @throws Refused when a credential is presented but is not recognised, is not valid in this
   *     tenant, or carries neither the verifier nor the operator role
   */
  public Optional<Reviewer> reviewer(
      com.integrallis.memory.api.provenance.TrustPolicy policy, String tenant, String presented) {
    var binding = present(presented, tenant);
    if (binding.isEmpty()) {
      return Optional.empty();
    }
    if (!binding.get().mayVerify()) {
      throw new Refused(
          "vouching for a review resolution needs a "
              + HEADER
              + " with the verifier or operator role");
    }
    return Optional.of(new Reviewer(binding.get(), policy.trustFor(tenant, binding.get().id())));
  }

  /**
   * A credentialed reviewer and the trust it vouches at.
   *
   * @param binding the credential presented
   * @param trust the trust the deployment gives its id
   */
  public record Reviewer(Binding binding, com.integrallis.memory.api.provenance.Trust trust) {}

  /** The presented credential's binding for this tenant; refused when presented but not valid. */
  private Optional<Binding> present(String presented, String tenant) {
    if (presented == null || presented.isBlank()) {
      return Optional.empty();
    }
    var binding =
        authenticate(presented)
            .orElseThrow(() -> new Refused("the " + HEADER + " presented is not recognised"));
    if (!binding.admits(tenant)) {
      throw new Refused("the " + HEADER + " presented is not valid in this tenant");
    }
    return Optional.of(binding);
  }

  /** How many credentials are configured: what {@code /api/v1/config} reports, naming none. */
  public int size() {
    return entries.size();
  }

  private static byte[] sha256(String secret) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(secret.getBytes(StandardCharsets.UTF_8));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
}
