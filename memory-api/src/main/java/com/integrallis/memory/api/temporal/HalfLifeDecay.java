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
package com.integrallis.memory.api.temporal;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;

/**
 * An exponential decay factor with a configurable half-life: {@code f(age) = 2^(-age / halfLife)}.
 *
 * <p>The result is {@code 1.0} at zero (or negative) age and halves every {@code halfLife} elapsed.
 * It is the shared time-decay primitive behind recency scoring (freshness and novelty) and, later,
 * recency-weighted graph edges.
 *
 * @param halfLife the elapsed time at which the factor falls to one half; must be positive
 */
public record HalfLifeDecay(Duration halfLife) {

  public HalfLifeDecay {
    Objects.requireNonNull(halfLife, "halfLife");
    if (halfLife.isZero() || halfLife.isNegative()) {
      throw new IllegalArgumentException("halfLife must be positive: " + halfLife);
    }
  }

  /**
   * Creates a decay whose half-life is the given number of days.
   *
   * @throws IllegalArgumentException if {@code days} is not positive and finite
   */
  public static HalfLifeDecay ofDays(double days) {
    if (!(days > 0.0)) { // also rejects NaN
      throw new IllegalArgumentException("days must be positive: " + days);
    }
    // In nanoseconds where they fit (#223): whole seconds turned a positive half-life shorter than
    // half a second into PT0S, which the constructor then refused.
    var nanos = days * 86_400e9;
    if (nanos < Long.MAX_VALUE) {
      return new HalfLifeDecay(Duration.ofNanos(Math.max(1L, Math.round(nanos))));
    }
    return new HalfLifeDecay(Duration.ofSeconds(Math.round(days * 86_400.0)));
  }

  /**
   * The decay factor for the given age, in {@code (0, 1]}. Ages at or below zero return {@code
   * 1.0}.
   */
  public double at(Duration age) {
    Objects.requireNonNull(age, "age");
    // Seconds with their fraction, on both sides (#223): whole seconds made a sub-second half-life
    // a division by zero and dropped the fraction of every age.
    double ageSeconds = seconds(age);
    if (ageSeconds <= 0.0) {
      return 1.0;
    }
    double ratio = ageSeconds / seconds(halfLife);
    return Math.pow(2.0, -ratio);
  }

  private static double seconds(Duration duration) {
    return duration.getSeconds() + duration.getNano() / 1e9;
  }

  /** The decay factor for the interval {@code [from, to]}. */
  public double between(Instant from, Instant to) {
    return at(Duration.between(from, to));
  }
}
