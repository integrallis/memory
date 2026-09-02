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
}
