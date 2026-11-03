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
package com.integrallis.memory.api.review;

import com.integrallis.memory.api.provenance.WriteAuthority;
import java.time.Instant;
import java.util.Objects;

/**
 * How a review item was settled (#84), and by whom under which authority — every resolution is an
 * admission, journalled with that authority.
 */
public record ReviewResolution(
    Action action, String by, WriteAuthority authority, Instant at, String reason) {

  /** The four ways to settle a conflict. */
  public enum Action {
    /** The incumbent stands; the candidate is retired (never deleted). */
    KEEP_INCUMBENT,
    /** The candidate becomes the belief; the incumbent is superseded. */
    ACCEPT_CANDIDATE,
    /** Both stand and both are recalled: the claims were not really in conflict. */
    KEEP_BOTH,
    /** The candidate is retired as noise; the reason is kept in the journal. */
    DISMISS
  }

  public ReviewResolution {
    Objects.requireNonNull(action, "action");
    Objects.requireNonNull(by, "by");
    Objects.requireNonNull(authority, "authority");
    Objects.requireNonNull(at, "at");
    reason = reason == null ? "" : reason;
  }
}
