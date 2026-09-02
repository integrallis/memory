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
 * An explicit permission given to a named principal or subject.
 *
 * @param granteeId the principal id (or subject id it acts for) receiving the grant
 * @param permissions what the grantee may do
 */
public record AccessGrant(String granteeId, Set<Permission> permissions) {

  public AccessGrant {
    Objects.requireNonNull(granteeId, "granteeId");
    if (granteeId.isBlank()) {
      throw new IllegalArgumentException("granteeId must not be blank");
    }
    permissions = Set.copyOf(permissions);
  }

  public boolean allows(Permission permission) {
    return permissions.contains(permission);
  }
}
