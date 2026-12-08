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
   * #477), a claim trunk (#451) or a compaction fold (#611). It is the meet of the sources under
   * the evaluator that enforces them (#628): whoever it admits, for whatever permission, every
   * source admits too.
   *
   * <p>A policy admits a principal when its clearance covers the sensitivity and then either its
   * visibility does (TENANT: everyone in the tenant; SEGMENT: whoever acts for the record's
   * subject; PRIVATE: the owner, by id; SHARED: nobody) or a grant to its id does. The meet is
   * built in those terms:
   *
   * <ul>
   *   <li>Sensitivity: the highest among the sources, so clearance admits the meet only where it
   *       admits every source.
   *   <li>Visibility: the narrowest of TENANT, SEGMENT and nobody, where PRIVATE and SHARED count
   *       as nobody. A source that admits everyone in the tenant or the segment adds no constraint
   *       beyond that.
   *   <li>Named principals (an owner, with every permission, and grantees, with their grant's
   *       permissions): kept with the permissions every source gives that id, where a TENANT source
   *       gives every id everything. A SEGMENT source admits an id only if that principal acts for
   *       the subject. A principal whose id is the subject always does, so a SEGMENT source gives
   *       {@code subjectId} everything (review of #630); for any other id an id alone cannot say,
   *       so it is taken to give nothing: the meet errs narrow, never wide. This is why another
   *       owner's PRIVATE source met with a SEGMENT one is readable by no one: the owner could be
   *       an agent acting for someone else.
   *   <li>Encoding: TENANT visibility with no grants (it admits everyone everything); SEGMENT
   *       visibility with the named principals other than the subject as grants; below that,
   *       PRIVATE to the owner when one id is the owner of every PRIVATE source and keeps every
   *       permission, the rest as grants; otherwise SHARED with the named principals as grants.
   * </ul>
   *
   * The meet of identical policies admits exactly who that policy admits. A meet can admit no one
   * ({@link #admitsNoOne}), as with two owners' PRIVATE records; it is still never wider than a
   * source. With no sources it is the default policy.
   *
   * <p>Every source must lie in the derived record's own tenant and segment, and {@code subjectId}
   * is that segment's subject (its scope id): the evaluator reads SEGMENT visibility, and the
   * subject's exemption from clearance, against the record's own scope, so a meet over records of
   * another tenant or segment means nothing.
   *
   * @param policies the sources' access policies
   * @param subjectId the scope id of the segment the sources and the derived record lie in
   */
  public static AccessPolicy narrowest(List<AccessPolicy> policies, String subjectId) {
    Objects.requireNonNull(policies, "policies");
    Objects.requireNonNull(subjectId, "subjectId");
    if (policies.isEmpty()) {
      return defaults();
    }
    var everything = java.util.EnumSet.allOf(Permission.class);
    var sensitivity = Sensitivity.PUBLIC;
    var base = Visibility.TENANT;
    java.util.Map<String, java.util.EnumSet<Permission>> named = null;
    for (var policy : policies) {
      if (policy.sensitivity().ordinal() > sensitivity.ordinal()) {
        sensitivity = policy.sensitivity();
      }
      var own = namedBy(policy, everything);
      var policyBase = baseOf(policy);
      if (named == null) {
        named = own;
      } else {
        var next = new java.util.LinkedHashMap<String, java.util.EnumSet<Permission>>();
        var ids = new java.util.LinkedHashSet<>(named.keySet());
        ids.addAll(own.keySet());
        for (var id : ids) {
          var left = admitsAll(base, id, subjectId) ? everything : named.get(id);
          var right = admitsAll(policyBase, id, subjectId) ? everything : own.get(id);
          if (left == null || right == null) {
            continue;
          }
          var both = java.util.EnumSet.copyOf(left);
          both.retainAll(right);
          if (!both.isEmpty()) {
            next.put(id, both);
          }
        }
        named = next;
      }
      base = narrower(base, policyBase);
    }
    if (base != Visibility.SHARED) {
      // TENANT admits everyone everything, so no grant adds to it; SEGMENT admits the subject, so
      // a grant naming it adds nothing. Dropping both keeps the meet of one policy the same as
      // the meet of that policy repeated (review 2 of #630), which the tier files groups by.
      var grants =
          base == Visibility.TENANT
              ? List.<AccessGrant>of()
              : grantsOf(named, base == Visibility.SEGMENT ? subjectId : null);
      return grants.isEmpty()
          ? defaults().withVisibility(base).withSensitivity(sensitivity)
          : new AccessPolicy(base, sensitivity, Optional.empty(), grants);
    }
    var owners =
        policies.stream()
            .filter(p -> p.visibility() == Visibility.PRIVATE)
            .map(AccessPolicy::ownerId)
            .distinct()
            .toList();
    if (owners.size() == 1
        && owners.getFirst().isPresent()
        && everything.equals(named.get(owners.getFirst().get()))) {
      var owner = owners.getFirst().get();
      return new AccessPolicy(
          Visibility.PRIVATE, sensitivity, Optional.of(owner), grantsOf(named, owner));
    }
    return new AccessPolicy(
        Visibility.SHARED, sensitivity, Optional.empty(), grantsOf(named, null));
  }

  /**
   * The access group {@code policy} falls in, as the key a caller files records under when it
   * condenses only records of one audience: the consolidation tier's lanes, the trunk rebuild's
   * groups and compaction's partitions (#633). Two policies have the same group exactly when the
   * evaluator admits the same principals for the same permissions under them, and the group is
   * itself a policy admitting exactly that.
   *
   * <p>It is the meet of the policy alone ({@link #narrowest}), with two encodings the meet keeps
   * apart made one: a principal named with every permission is the owner of a PRIVATE policy
   * whether it was the owner or a grantee (the first such id by name, when several are), and a
   * policy admitting no one for anything is one policy whatever its sensitivity.
   *
   * @param subjectId the scope id of the segment the record lies in, as for {@link #narrowest}
   */
  public static AccessPolicy group(AccessPolicy policy, String subjectId) {
    Objects.requireNonNull(policy, "policy");
    var meet = narrowest(List.of(policy), subjectId);
    if (meet.visibility() != Visibility.PRIVATE && meet.visibility() != Visibility.SHARED) {
      return meet;
    }
    var everything = java.util.EnumSet.allOf(Permission.class);
    var named = namedBy(meet, everything);
    if (named.isEmpty()) {
      // No visibility and no name: no one, for any permission, at any sensitivity.
      return NO_ONE;
    }
    var owner =
        new java.util.TreeMap<>(named)
            .entrySet().stream()
                .filter(entry -> entry.getValue().equals(everything))
                .map(java.util.Map.Entry::getKey)
                .findFirst();
    return owner.isPresent()
        ? new AccessPolicy(
            Visibility.PRIVATE, meet.sensitivity(), owner, grantsOf(named, owner.get()))
        : new AccessPolicy(
            Visibility.SHARED, meet.sensitivity(), Optional.empty(), grantsOf(named, null));
  }

  /** The group of every policy that admits no one for anything ({@link #group}). */
  private static final AccessPolicy NO_ONE =
      new AccessPolicy(Visibility.SHARED, Sensitivity.PUBLIC, Optional.empty(), List.of());

  /**
   * Whether visibility alone gives {@code id} every permission: TENANT gives everyone, SEGMENT
   * gives the subject, whose id always acts for itself.
   */
  private static boolean admitsAll(Visibility base, String id, String subjectId) {
    return base == Visibility.TENANT || (base == Visibility.SEGMENT && id.equals(subjectId));
  }

  /** TENANT or SEGMENT as is; PRIVATE and SHARED admit no one by visibility alone beyond names. */
  private static Visibility baseOf(AccessPolicy policy) {
    return switch (policy.visibility()) {
      case TENANT -> Visibility.TENANT;
      case SEGMENT -> Visibility.SEGMENT;
      case PRIVATE, SHARED -> Visibility.SHARED;
    };
  }

  private static Visibility narrower(Visibility a, Visibility b) {
    if (a == Visibility.SHARED || b == Visibility.SHARED) {
      return Visibility.SHARED;
    }
    return a == Visibility.SEGMENT || b == Visibility.SEGMENT
        ? Visibility.SEGMENT
        : Visibility.TENANT;
  }

  /** The ids a policy admits by name, with what each may do: its owner, then its grantees. */
  private static java.util.Map<String, java.util.EnumSet<Permission>> namedBy(
      AccessPolicy policy, java.util.EnumSet<Permission> everything) {
    var named = new java.util.LinkedHashMap<String, java.util.EnumSet<Permission>>();
    if (policy.visibility() == Visibility.PRIVATE && policy.ownerId().isPresent()) {
      named.put(policy.ownerId().get(), java.util.EnumSet.copyOf(everything));
    }
    for (var grant : policy.grants()) {
      if (grant.permissions().isEmpty()) {
        continue;
      }
      named
          .computeIfAbsent(grant.granteeId(), id -> java.util.EnumSet.noneOf(Permission.class))
          .addAll(grant.permissions());
    }
    return named;
  }

  private static List<AccessGrant> grantsOf(
      java.util.Map<String, java.util.EnumSet<Permission>> named, String owner) {
    // By grantee id, so policies that differ only in the order of their grants meet in one.
    var grants = new java.util.ArrayList<AccessGrant>();
    new java.util.TreeMap<>(named)
        .forEach(
            (id, permissions) -> {
              if (!id.equals(owner)) {
                grants.add(new AccessGrant(id, permissions));
              }
            });
    return grants;
  }
}
