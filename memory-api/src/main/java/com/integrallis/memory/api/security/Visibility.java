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

/**
 * Who may see a memory, before grants are considered.
 *
 * <p>All of these sit inside the tenant: tenant isolation is structural (the segment key space),
 * not a visibility level, and no visibility widens a memory beyond its tenant.
 */
public enum Visibility {
  /** The owning principal only. */
  PRIVATE,
  /** Anyone acting for the segment's subject — the default, matching the store's scoping. */
  SEGMENT,
  /** Any principal of the tenant. */
  TENANT,
  /** Only principals holding an explicit grant. */
  SHARED
}
