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
package com.integrallis.memory.security;

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.security.Permission;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.security.PrincipalType;

/**
 * The default evaluator: enforces the record's own {@code AccessPolicy}.
 *
 * <p>Rules, in order, all inside the tenant wall:
 *
 * <ol>
 *   <li><b>Tenant mismatch denies everything.</b> Not as policy but as belt-and-braces: the segment
 *       key space already makes cross-tenant reads structurally impossible, and this evaluator
 *       refuses even a record somehow presented across that line.
 *   <li><b>Clearance gates content — except for the data subject themselves.</b> A principal below
 *       the record's sensitivity reads nothing, whatever the visibility says. The one exemption is
 *       a USER principal who <em>is</em> the record's subject: sensitivity exists to keep
 *       lower-clearance <em>agents and other users</em> away from sensitive content, not to lock a
 *       person out of memories about them — found live when PII annotation (which raises
 *       sensitivity to CONFIDENTIAL) made a freshly stored memory unreadable by the very user who
 *       stored it. Agents acting for the subject still need clearance; that is the point of
 *       clearance.
 *   <li><b>Visibility, then grants.</b> PRIVATE admits the owner; SEGMENT admits principals acting
 *       for the record's subject; TENANT admits the tenant; SHARED admits only explicit grants. A
 *       grant can also widen PRIVATE/SEGMENT for a named principal.
 * </ol>
 */
public final class PolicyAccessEvaluator implements MemoryAccessEvaluator {

  @Override
  public boolean permits(Principal principal, MemoryRecord record, Permission permission) {
    if (!principal.tenantId().equals(record.scope().tenantId())) {
      return false;
    }
    var policy = record.access();
    var subjectThemselves =
        principal.type() == PrincipalType.USER && principal.id().equals(record.scope().scopeId());
    if (!subjectThemselves && !principal.clearance().admits(policy.sensitivity())) {
      return false;
    }
    var byVisibility =
        switch (policy.visibility()) {
          case PRIVATE -> policy.ownerId().map(principal.id()::equals).orElse(false);
          case SEGMENT -> principal.canActFor(record.scope().scopeId());
          case TENANT -> true;
          case SHARED -> false;
        };
    return byVisibility || policy.grantAllows(principal.id(), permission);
  }
}
