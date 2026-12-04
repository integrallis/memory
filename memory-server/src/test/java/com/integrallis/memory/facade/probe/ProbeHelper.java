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
package com.integrallis.memory.facade.probe;

import com.integrallis.memory.api.erasure.ErasureAuthority;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.facade.Memory;

/**
 * Negative control for {@code RoutePrincipalConformanceTest}: static helpers in a facade package,
 * outside the adapter code, of the shapes a route could hide a bypass behind. Never called.
 */
public final class ProbeHelper {

  private ProbeHelper() {}

  /** #157's shape, one static call away from the route. */
  public static void clearUnchecked(Memory memory, MemoryScope session) {
    memory.clearSession(session);
  }

  /** #474's shape behind a helper: an approval naming whoever the caller typed. */
  public static Principal forge(String issuedBy, MemoryScope scope) {
    return new ErasureAuthority.Decision.Allowed(issuedBy).principalFor(scope);
  }

  /** #474's original shape behind a helper: the data subject as the operator. */
  public static Principal asSubject(MemoryScope scope) {
    return Principal.user(scope.scopeId(), scope.tenantId());
  }
}
