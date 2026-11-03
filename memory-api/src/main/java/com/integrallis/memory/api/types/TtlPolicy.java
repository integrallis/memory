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
package com.integrallis.memory.api.types;

import java.time.Duration;
import java.util.Objects;
import java.util.Optional;

/**
 * How long memories of a type live, absent anything else happening to them.
 *
 * <p>The shape is the reference system's (TTLPolicy.java:18–30, ledgered): a default lifetime, a
 * hard maximum no extension may pass, an optional extension granted on access, and a pinned bypass.
 * An empty default means the type never expires.
 *
 * @param defaultTtl how long a memory lives from its valid-from, empty for never
 * @param maxTtl the lifetime no amount of access may extend past, empty for unbounded
 * @param extendOnAccess whether reading a memory grants it more time
 * @param extensionAmount how much time an access grants, measured from the access
 * @param pinnedBypassesTtl whether a memory marked pinned ignores expiry entirely
 */
public record TtlPolicy(
    Optional<Duration> defaultTtl,
    Optional<Duration> maxTtl,
    boolean extendOnAccess,
    Duration extensionAmount,
    boolean pinnedBypassesTtl) {

  public TtlPolicy {
    Objects.requireNonNull(defaultTtl, "defaultTtl");
    Objects.requireNonNull(maxTtl, "maxTtl");
    Objects.requireNonNull(extensionAmount, "extensionAmount");
    if (extendOnAccess && extensionAmount.isZero()) {
      throw new IllegalArgumentException("extendOnAccess without an extension amount");
    }
  }

  /** No expiry at all — the timeless types. */
  public static TtlPolicy none() {
    return new TtlPolicy(Optional.empty(), Optional.empty(), false, Duration.ZERO, true);
  }

  public static TtlPolicy of(
      Duration defaultTtl, Duration maxTtl, Duration extensionAmount, boolean pinnedBypasses) {
    return new TtlPolicy(
        Optional.of(defaultTtl), Optional.of(maxTtl), true, extensionAmount, pinnedBypasses);
  }

  /**
   * {@code default=P7D max=P30D extend=PT6H pinnedBypass=true}, or {@code none} when nothing
   * expires: one line a harness can assert on (#37).
   */
  public String describe() {
    if (defaultTtl.isEmpty() && maxTtl.isEmpty()) {
      return "none";
    }
    return "default="
        + defaultTtl.map(Object::toString).orElse("none")
        + " max="
        + maxTtl.map(Object::toString).orElse("none")
        + " extend="
        + (extendOnAccess ? extensionAmount.toString() : "no")
        + " pinnedBypass="
        + pinnedBypassesTtl;
  }
}
