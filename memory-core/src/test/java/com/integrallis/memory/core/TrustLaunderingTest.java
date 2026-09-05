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
package com.integrallis.memory.core;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.provenance.Trust;
import org.junit.jupiter.api.Test;

/** Trust cannot be gained by passing through a summariser. */
class TrustLaunderingTest {

  @Test
  void aDerivationIsWorthNoMoreThanItsWeakestSource() {
    // The laundering path: five trusted chunks and one poisoned one become a summary in which the
    // poisoned sentence is no longer separable. Taking the maximum, or taking no view, is how a
    // summariser silently washes a taint nobody decided to clear.
    var mixed =
        Trust.AUTHORITATIVE.and(Trust.AUTHORITATIVE).and(Trust.UNTRUSTED).and(Trust.CORROBORATED);

    assertThat(mixed).isEqualTo(Trust.UNTRUSTED);
  }

  @Test
  void theCeilingSurvivesASecondRoundOfDerivation() {
    // Sections become arcs become a global summary. If the ceiling did not ride on the derived
    // record, the second round would read its sources as untainted and launder them again.
    var section = Trust.AUTHORITATIVE.and(Trust.UNTRUSTED);
    var arc = section.and(Trust.AUTHORITATIVE);
    var global = arc.and(Trust.CORROBORATED);

    assertThat(global).isEqualTo(Trust.UNTRUSTED);
  }

  @Test
  void combiningIsOrderIndependent() {
    assertThat(Trust.UNTRUSTED.and(Trust.AUTHORITATIVE))
        .isEqualTo(Trust.AUTHORITATIVE.and(Trust.UNTRUSTED));
  }

  @Test
  void anUnreadableDeclarationFallsBackRatherThanBeingBelieved() {
    assertThat(Trust.of(java.util.Map.of(Trust.TRUST_KEY, "VERY-DEFINITELY-TRUE")))
        .isEqualTo(Trust.REPORTED);
    assertThat(Trust.of(java.util.Map.of())).isEqualTo(Trust.REPORTED);
    assertThat(Trust.of(null)).isEqualTo(Trust.REPORTED);
    // Case and spacing must not decide how much we believe something.
    assertThat(Trust.of(java.util.Map.of(Trust.TRUST_KEY, " authoritative ")))
        .isEqualTo(Trust.AUTHORITATIVE);
  }

  @Test
  void orderingIsLeastToMost() {
    assertThat(Trust.AUTHORITATIVE.atLeast(Trust.UNTRUSTED)).isTrue();
    assertThat(Trust.UNTRUSTED.atLeast(Trust.REPORTED)).isFalse();
    assertThat(Trust.REPORTED.atLeast(Trust.REPORTED)).isTrue();
  }
}
