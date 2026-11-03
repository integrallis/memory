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

import com.integrallis.memory.api.temporal.HalfLifeDecay;
import java.util.Objects;
import java.util.Optional;

/**
 * When a type's memories are retired for relevance rather than age.
 *
 * <p>The shape is the reference system's (ForgettingPolicy.java:18–36, ledgered). Forgetting here
 * is always reversible — it retires by invalidation claim, never by deletion — so a policy being
 * aggressive costs recall, not history.
 *
 * @param enabled whether this type forgets at all
 * @param eviction how the overflow victim is chosen when the type is over capacity
 * @param decay the retention curve scoring how alive a memory still is, if decay applies
 * @param minImportance the decayed score below which a memory is retired regardless of capacity
 * @param maxMemories how many live memories of the type a segment keeps
 */
public record ForgettingPolicy(
    boolean enabled,
    Eviction eviction,
    Optional<HalfLifeDecay> decay,
    double minImportance,
    int maxMemories) {

  /** How an over-capacity victim is chosen. */
  public enum Eviction {
    /** Lowest decay-weighted importance goes first. */
    DECAY_SCORE,
    /** Least recently accessed goes first. */
    LRU
  }

  public ForgettingPolicy {
    Objects.requireNonNull(eviction, "eviction");
    Objects.requireNonNull(decay, "decay");
    if (minImportance < 0 || minImportance > 1) {
      throw new IllegalArgumentException("minImportance must be in [0,1]: " + minImportance);
    }
    if (maxMemories < 1) {
      throw new IllegalArgumentException("maxMemories must be positive: " + maxMemories);
    }
  }

  /** The timeless types: nothing is ever forgotten. */
  public static ForgettingPolicy never() {
    return new ForgettingPolicy(false, Eviction.LRU, Optional.empty(), 0.0, Integer.MAX_VALUE);
  }

  public ForgettingPolicy withMaxMemories(int newMax) {
    return new ForgettingPolicy(enabled, eviction, decay, minImportance, newMax);
  }

  public ForgettingPolicy withMinImportance(double newMin) {
    return new ForgettingPolicy(enabled, eviction, decay, newMin, maxMemories);
  }

  /**
   * {@code off}, or {@code eviction=DECAY_SCORE decay=PT24H minImportance=0.1 max=1000}: one line a
   * harness can assert on (#37).
   */
  public String describe() {
    if (!enabled) {
      return "off";
    }
    return "eviction="
        + eviction
        + " decay="
        + decay.map(d -> d.halfLife().toString()).orElse("none")
        + " minImportance="
        + minImportance
        + " max="
        + maxMemories;
  }
}
