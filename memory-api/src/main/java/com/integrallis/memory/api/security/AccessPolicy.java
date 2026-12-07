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

import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Who may do what with one memory.
 *
 * <p>Attached to every record from day one, so access control is a property of the memory rather
 * than of whichever API surface happens to serve it. The default — segment visibility, internal
 * sensitivity, no owner, no grants — reproduces exactly the behaviour of a store with no security
 * configured, which keeps the unsecured path honest rather than special-cased.
 *
 * @param visibility who may see this memory, before grants
 * @param sensitivity the clearance required to read its content
 * @param ownerId the principal that owns it, if ownership is meaningful for it
 * @param grants explicit permissions beyond what visibility implies
 */
public record AccessPolicy(
    Visibility visibility,
    Sensitivity sensitivity,
    Optional<String> ownerId,
    List<AccessGrant> grants) {

  private static final AccessPolicy DEFAULTS =
      new AccessPolicy(Visibility.SEGMENT, Sensitivity.INTERNAL, Optional.empty(), List.of());

  public AccessPolicy {
    Objects.requireNonNull(visibility, "visibility");
    Objects.requireNonNull(sensitivity, "sensitivity");
    Objects.requireNonNull(ownerId, "ownerId");
    grants = List.copyOf(grants);
  }

  /** Segment visibility, internal sensitivity, no owner, no grants. */
  public static AccessPolicy defaults() {
    return DEFAULTS;
  }

  public static AccessPolicy ownedBy(String ownerId) {
    return new AccessPolicy(
        Visibility.PRIVATE, Sensitivity.INTERNAL, Optional.of(ownerId), List.of());
  }

  public AccessPolicy withVisibility(Visibility newVisibility) {
    return new AccessPolicy(newVisibility, sensitivity, ownerId, grants);
  }

  public AccessPolicy withSensitivity(Sensitivity newSensitivity) {
    return new AccessPolicy(visibility, newSensitivity, ownerId, grants);
  }

  public AccessPolicy withGrant(AccessGrant grant) {
    var next = new java.util.ArrayList<>(grants);
    next.add(Objects.requireNonNull(grant, "grant"));
    return new AccessPolicy(visibility, sensitivity, ownerId, next);
  }

  /** The grant to {@code granteeId} allowing {@code permission}, if any. */
  public boolean grantAllows(String granteeId, Permission permission) {
    return grants.stream()
        .anyMatch(grant -> grant.granteeId().equals(granteeId) && grant.allows(permission));
  }

  /**
   * Whether no principal at all may read under this policy: neither visibility nor any grant admits
   * anyone (#628). A derived record whose sources meet in such a policy would be invisible to every
   * reader, so a caller that would replace its sources with it does not condense them instead.
   */
  public boolean admitsNoOne() {
    var byVisibility =
        switch (visibility) {
          case TENANT, SEGMENT -> true;
          case PRIVATE -> ownerId.isPresent();
          case SHARED -> false;
        };
    return !byVisibility && grants.stream().noneMatch(grant -> grant.allows(Permission.READ));
  }

  /**
   * The access policy of a record that restates records with these policies: a summary (review of
   * #477) or a claim trunk (#451). It is readable only by those who could read every one of them;
   * the one rule for every derived record that carries its sources' text.
   *
   * <ul>
   *   <li>Sensitivity: the highest among the sources.
   *   <li>Visibility: the narrowest. TENANT only when every source is; SEGMENT when no source is
   *       narrower; PRIVATE to the one owner when every narrower source is that owner's PRIVATE
   *       record; otherwise SHARED, readable only through a grant.
   *   <li>Grants: only those every narrower source carries, and only for PRIVATE or SHARED (a wider
   *       visibility needs none).
   * </ul>
   *
   * With no sources it is the default policy.
   */
  public static AccessPolicy narrowest(List<AccessPolicy> policies) {
    Objects.requireNonNull(policies, "policies");
    var defaults = AccessPolicy.defaults();
    if (policies.isEmpty()) {
      return defaults;
    }
    var sensitivity = defaults.sensitivity();
    for (var policy : policies) {
      if (policy.sensitivity().ordinal() > sensitivity.ordinal()) {
        sensitivity = policy.sensitivity();
      }
    }
    var narrow =
        policies.stream()
            .filter(
                p -> p.visibility() == Visibility.PRIVATE || p.visibility() == Visibility.SHARED)
            .toList();
    if (narrow.isEmpty()) {
      var allTenant = policies.stream().allMatch(p -> p.visibility() == Visibility.TENANT);
      return defaults
          .withVisibility(allTenant ? Visibility.TENANT : Visibility.SEGMENT)
          .withSensitivity(sensitivity);
    }
    var grants = new java.util.ArrayList<>(narrow.getFirst().grants());
    for (var policy : narrow) {
      grants.retainAll(policy.grants());
    }
    var owners = narrow.stream().map(AccessPolicy::ownerId).distinct().toList();
    var onePrivateOwner =
        narrow.stream().allMatch(p -> p.visibility() == Visibility.PRIVATE)
            && owners.size() == 1
            && owners.getFirst().isPresent();
    return new AccessPolicy(
        onePrivateOwner ? Visibility.PRIVATE : Visibility.SHARED,
        sensitivity,
        onePrivateOwner ? owners.getFirst() : java.util.Optional.empty(),
        grants);
  }
}
