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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;
import static org.assertj.core.api.Assertions.within;

import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;

/** Specification for {@link HalfLifeDecay}, an exponential time-decay factor in {@code (0, 1]}. */
class HalfLifeDecayTest {

  @Test
  void at_zeroAge_isOne() {
    var decay = HalfLifeDecay.ofDays(30);

    assertThat(decay.at(Duration.ZERO)).isCloseTo(1.0, within(1e-9));
  }

  @Test
  void at_oneHalfLife_isOneHalf() {
    var decay = HalfLifeDecay.ofDays(30);

    assertThat(decay.at(Duration.ofDays(30))).isCloseTo(0.5, within(1e-9));
  }

  @Test
  void at_twoHalfLives_isOneQuarter() {
    var decay = HalfLifeDecay.ofDays(30);

    assertThat(decay.at(Duration.ofDays(60))).isCloseTo(0.25, within(1e-9));
  }

  @Test
  void at_negativeAge_isClampedToOne() {
    var decay = HalfLifeDecay.ofDays(7);

    assertThat(decay.at(Duration.ofDays(-3))).isCloseTo(1.0, within(1e-9));
  }

  @Test
  void at_isMonotonicallyDecreasing() {
    var decay = HalfLifeDecay.ofDays(7);

    double d1 = decay.at(Duration.ofDays(1));
    double d5 = decay.at(Duration.ofDays(5));
    double d20 = decay.at(Duration.ofDays(20));

    assertThat(d1).isGreaterThan(d5);
    assertThat(d5).isGreaterThan(d20);
    assertThat(d20).isGreaterThan(0.0);
  }

  @Test
  void between_usesElapsedTime() {
    var decay = HalfLifeDecay.ofDays(30);
    var from = Instant.parse("2026-01-01T00:00:00Z");
    var to = from.plus(Duration.ofDays(30));

    assertThat(decay.between(from, to)).isCloseTo(0.5, within(1e-9));
  }

  @Test
  void construction_rejectsNullHalfLife() {
    assertThatNullPointerException().isThrownBy(() -> new HalfLifeDecay(null));
  }

  @Test
  void construction_rejectsZeroOrNegativeHalfLife() {
    assertThatIllegalArgumentException().isThrownBy(() -> new HalfLifeDecay(Duration.ZERO));
    assertThatIllegalArgumentException().isThrownBy(() -> new HalfLifeDecay(Duration.ofDays(-1)));
  }

  @Test
  void ofDays_rejectsNonPositive() {
    assertThatIllegalArgumentException().isThrownBy(() -> HalfLifeDecay.ofDays(0));
    assertThatIllegalArgumentException().isThrownBy(() -> HalfLifeDecay.ofDays(-5));
    assertThatIllegalArgumentException().isThrownBy(() -> HalfLifeDecay.ofDays(Double.NaN));
  }

  // --- sub-second precision (class 2, scale and unit) ----------------------

  @Test
  void at_aSubSecondHalfLife_decaysByTheFormulaNotToZero() {
    // The constructor accepts any positive Duration, so the arithmetic must not divide by its
    // whole seconds: PT0.5S has zero of them, and the ratio became infinite.
    var decay = new HalfLifeDecay(Duration.ofMillis(500));

    assertThat(decay.at(Duration.ofSeconds(1))).isCloseTo(0.25, within(1e-9));
  }

  @Test
  void at_countsTheFractionOfASecond() {
    var decay = new HalfLifeDecay(Duration.ofSeconds(1));

    assertThat(decay.at(Duration.ofMillis(1500))).isCloseTo(Math.pow(2, -1.5), within(1e-9));
  }

  @Test
  void ofDays_aPositiveDurationShorterThanASecondIsAccepted() {
    // days > 0 is the stated contract; rounding to whole seconds turned 1e-6 days into zero.
    var decay = HalfLifeDecay.ofDays(1e-6);

    assertThat(decay.halfLife()).isPositive();
  }
}
