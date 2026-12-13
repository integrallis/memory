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

import com.integrallis.memory.api.security.PrincipalType;
import com.integrallis.memory.api.security.Sensitivity;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * What a presented credential resolves to (#458 S1, docs/proposals/credential-identity.md section
 * 4.1): the principal it names and what it permits. Nothing here comes from a request; {@link
 * RequestIdentity} narrows a request's fields against it.
 *
 * <p>An allowlist entry is an exact value, {@code *} for any, or, for partitions, a prefix ending
 * in {@code *} ({@code ch-*}).
 *
 * @param keyId the principals-file entry that matched; empty for the bootstrap token
 * @param principal the principal's id; empty for asserted identity, where each request names it
 * @param type the principal's type; {@code USER} for asserted identity, whose requests name a user
 *     or an agent for one
 * @param tenants the tenants the credential reaches
 * @param partitions the partitions (segment scope ids) it reaches besides its principal's own
 * @param agents the agents a request may name ({@code agentId}); an AGENT principal is always its
 *     own agent and names no other
 * @param actsFor the users a connector may act for (read in slice S2; reported now)
 * @param capabilities named capabilities (read by later slices; reported now)
 * @param sources the trust sources a write may name; the principal's own id is always its default
 * @param authorities the write authorities ({@code WriteAuthority} names) a write may claim
 * @param roles the principal's roles (read in slice S5; reported now)
 * @param groups the principal's groups (read in slice S3; reported now)
 * @param clearance the highest sensitivity the principal may read
 * @param asserted true only for the bootstrap token: the request's fields name the principal
 */
public record CallerBinding(
    Optional<String> keyId,
    Optional<String> principal,
    PrincipalType type,
    Set<String> tenants,
    Set<String> partitions,
    Set<String> agents,
    Set<String> actsFor,
    Set<String> capabilities,
    Set<String> sources,
    Set<String> authorities,
    Set<String> roles,
    Set<String> groups,
    Sensitivity clearance,
    boolean asserted) {

  /** The request attribute {@link ApiTokenFilter} puts the binding under. */
  public static final String ATTRIBUTE = CallerBinding.class.getName();

  /** Any value. */
  public static final String ANY = "*";

  /**
   * The bootstrap token's binding (proposal section 3.4): every tenant, partition, agent, source
   * and authority, with asserted identity. Today's behaviour as a binding.
   */
  public static final CallerBinding ASSERTED =
      new CallerBinding(
          Optional.empty(),
          Optional.empty(),
          PrincipalType.USER,
          Set.of(ANY),
          Set.of(ANY),
          Set.of(ANY),
          Set.of(ANY),
          Set.of(ANY),
          Set.of(ANY),
          Set.of(ANY),
          Set.of(),
          Set.of(),
          Sensitivity.INTERNAL,
          true);

  public CallerBinding {
    Objects.requireNonNull(keyId, "keyId");
    Objects.requireNonNull(principal, "principal");
    Objects.requireNonNull(type, "type");
    tenants = Set.copyOf(tenants);
    partitions = Set.copyOf(partitions);
    agents = Set.copyOf(agents);
    actsFor = Set.copyOf(actsFor);
    capabilities = Set.copyOf(capabilities);
    sources = Set.copyOf(sources);
    authorities = Set.copyOf(authorities);
    roles = Set.copyOf(roles);
    if (roles.stream().anyMatch(role -> role.isBlank() || role.contains(","))) {
      throw new IllegalArgumentException("author roles must be nonempty names without commas");
    }
    groups = Set.copyOf(groups);
    Objects.requireNonNull(clearance, "clearance");
    if (!asserted && principal.isEmpty()) {
      throw new IllegalArgumentException("a credential binding names its principal");
    }
    if (tenants.isEmpty()) {
      throw new IllegalArgumentException("a binding reaches at least one tenant");
    }
  }

  /** {@code asserted} or {@code credential}, as {@code /api/v1/config} reports it. */
  public String identity() {
    return asserted ? "asserted" : "credential";
  }

  /** Whether {@code value} is in an allowlist of exact values and {@code *}. */
  static boolean allows(Set<String> allowlist, String value) {
    return allowlist.contains(ANY) || allowlist.contains(value);
  }

  /** Whether {@code partition} is in the partitions allowlist, prefixes ({@code ch-*}) included. */
  boolean allowsPartition(String partition) {
    for (var entry : partitions) {
      if (entry.equals(ANY) || entry.equals(partition)) {
        return true;
      }
      if (entry.endsWith(ANY)
          && entry.length() > 1
          && partition.startsWith(entry.substring(0, entry.length() - 1))) {
        return true;
      }
    }
    return false;
  }

  @Override
  public String toString() {
    return "CallerBinding["
        + identity()
        + principal.map(p -> ", principal=" + p).orElse("")
        + keyId.map(k -> ", keyId=" + k).orElse("")
        + "]";
  }
}
