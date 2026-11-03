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

/**
 * Agent {@code reader} may read memories agent {@code owner} wrote, at most {@code cap} of them per
 * recall (#83). Borrowing is explicit and bounded: without a grant, agent isolation keeps one
 * agent's memories out of another's recall, and with one the cap limits how much of another agent's
 * context can flood a reader's window.
 */
public record AgentGrant(String reader, String owner, int cap) {

  public AgentGrant {
    Objects.requireNonNull(reader, "reader");
    Objects.requireNonNull(owner, "owner");
    if (cap < 1) {
      throw new IllegalArgumentException("a grant's cap must be at least 1: " + cap);
    }
  }

  /** {@code reader>owner:cap}, the configuration form. */
  public String describe() {
    return reader + ">" + owner + ":" + cap;
  }
}
