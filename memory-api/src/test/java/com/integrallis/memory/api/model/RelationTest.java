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
package com.integrallis.memory.api.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.within;

import com.integrallis.memory.api.temporal.TemporalValidity;
import java.time.Instant;
import org.junit.jupiter.api.Test;

/**
 * Specification for {@link Relation}, a bi-temporal subject–predicate–object fact. Contradictions
 * are detected by a shared subject+predicate with a different object (refactor-plan §6.1/§6.2).
 */
class RelationTest {

  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant T1 = Instant.parse("2026-04-01T00:00:00Z");
  private static final Instant T2 = Instant.parse("2026-06-01T00:00:00Z");
  private static final Instant T3 = Instant.parse("2026-09-01T00:00:00Z");

  @Test
  void of_shorthand_hasUnitWeightAndOpenValidity() {
    var r = Relation.of("jordan", "lives_in", "denver", T0);

    assertThat(r.subject()).isEqualTo("jordan");
    assertThat(r.predicate()).isEqualTo("lives_in");
    assertThat(r.object()).isEqualTo("denver");
    assertThat(r.weight()).isCloseTo(1.0, within(1e-9));
    assertThat(r.validity().isOpenValidity()).isTrue();
  }

  @Test
  void isValidAt_delegatesToValidity() {
    var r = Relation.of("jordan", "lives_in", "denver", T0);

    assertThat(r.isValidAt(T1)).isTrue();
    assertThat(r.isValidAt(T0.minusSeconds(1))).isFalse();
  }

  @Test
  void invalidate_closesValidity_immutably() {
    var r = Relation.of("jordan", "lives_in", "denver", T0);

    var closed = r.invalidate(T2);

    assertThat(closed.isValidAt(T1)).isTrue(); // was true before
    assertThat(closed.isValidAt(T3)).isFalse(); // not true now
    assertThat(r.isValidAt(T3)).isTrue(); // original unchanged
  }

  @Test
  void contradiction_isSharedSubjectPredicateWithDifferentObject() {
    var denver = Relation.of("jordan", "lives_in", "denver", T0);
    var boston = Relation.of("jordan", "lives_in", "boston", T2);
    var otherPredicate = Relation.of("jordan", "works_at", "denver", T0);

    // same subject+predicate groups them for contradiction detection...
    assertThat(boston.subjectPredicateKey()).isEqualTo(denver.subjectPredicateKey());
    // ...but the full identity differs (different object)
    assertThat(boston.key()).isNotEqualTo(denver.key());
    // a different predicate does not collide
    assertThat(otherPredicate.subjectPredicateKey()).isNotEqualTo(denver.subjectPredicateKey());
  }

  @Test
  void withWeight_replacesWeight_immutably() {
    var r = Relation.of("jordan", "protagonist_in", "s1", T0);

    var weighted = r.withWeight(1.9);

    assertThat(weighted.weight()).isCloseTo(1.9, within(1e-9));
    assertThat(r.weight()).isCloseTo(1.0, within(1e-9)); // original unchanged
  }

  @Test
  void construction_rejectsBlankParts() {
    var validity = TemporalValidity.startingAt(T0, T0);

    assertThatIllegalArgumentException()
        .isThrownBy(() -> new Relation(" ", "p", "o", 1.0, validity));
    assertThatIllegalArgumentException()
        .isThrownBy(() -> new Relation("s", " ", "o", 1.0, validity));
    assertThatIllegalArgumentException()
        .isThrownBy(() -> new Relation("s", "p", " ", 1.0, validity));
  }

  @Test
  void construction_rejectsNegativeOrNonFiniteWeight() {
    var validity = TemporalValidity.startingAt(T0, T0);

    assertThatIllegalArgumentException()
        .isThrownBy(() -> new Relation("s", "p", "o", -0.1, validity));
    assertThatIllegalArgumentException()
        .isThrownBy(() -> new Relation("s", "p", "o", Double.NaN, validity));
    assertThatIllegalArgumentException()
        .isThrownBy(() -> new Relation("s", "p", "o", Double.POSITIVE_INFINITY, validity));
  }

  @Test
  void subjectPredicateKey_isUnambiguousAcrossPartBoundaries() {
    var a = Relation.of("a b", "c", "o", T0);
    var b = Relation.of("a", "b c", "o", T0);

    assertThat(a.subjectPredicateKey()).isNotEqualTo(b.subjectPredicateKey());
    assertThat(a.key()).isNotEqualTo(b.key());
  }

  @Test
  void valueEqualityAndHashCode() {
    var a = Relation.of("s", "p", "o", T0);
    var b = Relation.of("s", "p", "o", T0);

    assertThat(a).isEqualTo(b).hasSameHashCodeAs(b);
  }
}
