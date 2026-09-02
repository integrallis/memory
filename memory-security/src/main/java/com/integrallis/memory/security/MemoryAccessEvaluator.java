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

/**
 * Decides whether a principal may perform an operation on a memory.
 *
 * <p>An SPI so that deployments with their own authorization systems — Spring Security method
 * rules, OPA, entitlement services — can substitute their judgment. The default implementation
 * enforces the record's own {@code AccessPolicy}.
 */
@FunctionalInterface
public interface MemoryAccessEvaluator {

  boolean permits(Principal principal, MemoryRecord record, Permission permission);
}
