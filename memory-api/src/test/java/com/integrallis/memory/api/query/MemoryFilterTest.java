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
package com.integrallis.memory.api.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Specification for {@link MemoryFilter}. Its {@code matches} method is the reference semantics: a
 * store that pushes a filter down to its own engine must agree with it exactly.
 */
class MemoryFilterTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant T1 = Instant.parse("2026-04-01T00:00:00Z");
  private static final Instant T2 = Instant.parse("2026-06-01T00:00:00Z");
  private static final Instant T3 = Instant.parse("2026-09-01T00:00:00Z");

  private static MemoryRecord record(MemoryType type, Map<String, String> metadata) {
    return MemoryRecord.create("m1", SCOPE, type, "content", metadata, T0);
  }

  @Test
  void any_matchesEverything() {
    assertThat(MemoryFilter.any().matches(record(MemoryType.SEMANTIC, Map.of()))).isTrue();
    assertThat(MemoryFilter.any().isUnconstrained()).isTrue();
  }

  // --- type ----------------------------------------------------------------

  @Test
  void withoutTypeIds_dropsTheNamedTypesAndKeepsTheRest() {
    var filter = MemoryFilter.any().withoutTypeIds("source");

    assertThat(filter.matches(record(MemoryType.SEMANTIC, Map.of()))).isTrue();
    assertThat(
            filter.matches(
                MemoryRecord.create("s1", SCOPE, "source", "the raw text", Map.of(), T0)))
        .isFalse();
    assertThat(filter.isUnconstrained()).isFalse();
    assertThat(filter.excludedTypeIds()).containsExactly("source");
  }

  @Test
  void anExplicitTypeListOverridesAnExclusion() {
    // Naming a type is the way to read what is hidden by default: the inclusion wins.
    var filter = MemoryFilter.any().withoutTypeIds("source").withTypeIds("source");

    assertThat(
            filter.matches(
                MemoryRecord.create("s1", SCOPE, "source", "the raw text", Map.of(), T0)))
        .isTrue();
    assertThat(filter.excludedTypeIds()).isEmpty();
  }

  @Test
  void anExclusionNarrowsAnInclusionList() {
    var filter = MemoryFilter.any().withTypeIds("semantic", "source").withoutTypeIds("source");

    assertThat(filter.matches(record(MemoryType.SEMANTIC, Map.of()))).isTrue();
    assertThat(
            filter.matches(
                MemoryRecord.create("s1", SCOPE, "source", "the raw text", Map.of(), T0)))
        .isFalse();
    assertThat(filter.typeIds()).containsExactly("semantic");
  }

  @Test
  void withTypeIds_keepsOnlyTheNamedTypes() {
    var filter = MemoryFilter.any().withTypeIds("semantic", "episodic");

    assertThat(filter.matches(record(MemoryType.SEMANTIC, Map.of()))).isTrue();
    assertThat(filter.matches(record(MemoryType.EPISODIC, Map.of()))).isTrue();
    assertThat(filter.matches(record(MemoryType.ENTITY, Map.of()))).isFalse();
  }

  @Test
  void withTypeIds_acceptsACustomVerticalType() {
    var filter = MemoryFilter.any().withTypeIds("clinical-finding");
    var clinical =
        MemoryRecord.create("c1", SCOPE, "clinical-finding", "elevated BP", Map.of(), T0);

    assertThat(filter.matches(clinical)).isTrue();
    assertThat(filter.matches(record(MemoryType.SEMANTIC, Map.of()))).isFalse();
  }

  // --- bi-temporal ---------------------------------------------------------

  @Test
  void validAt_selectsMemoriesTrueInTheWorldAtThatInstant() {
    var closed = record(MemoryType.ENTITY, Map.of()).invalidate(T2);

    assertThat(MemoryFilter.any().validAt(T1).matches(closed)).isTrue(); // was true then
    assertThat(MemoryFilter.any().validAt(T3).matches(closed)).isFalse(); // not true now
  }

  @Test
  void knownAt_selectsMemoriesTheSystemHeldAtThatInstant() {
    var superseded = record(MemoryType.SEMANTIC, Map.of()).supersede(T2);

    assertThat(MemoryFilter.any().knownAt(T1).matches(superseded)).isTrue();
    assertThat(MemoryFilter.any().knownAt(T3).matches(superseded)).isFalse();
  }

  @Test
  void validAtAndKnownAt_combineAsABitemporalSlice() {
    var record = record(MemoryType.SEMANTIC, Map.of()).invalidate(T2);
    var filter = MemoryFilter.any().validAt(T1).knownAt(T3);

    assertThat(filter.matches(record)).isTrue(); // valid in April, still the current record

    assertThat(MemoryFilter.any().validAt(T3).knownAt(T3).matches(record)).isFalse();
  }

  @Test
  void asOf_isShorthandForBothTimelinesAtTheSameInstant() {
    var record = record(MemoryType.SEMANTIC, Map.of());

    assertThat(MemoryFilter.any().asOf(T1)).isEqualTo(MemoryFilter.any().validAt(T1).knownAt(T1));
    assertThat(MemoryFilter.any().asOf(T1).matches(record)).isTrue();
  }

  // --- importance ----------------------------------------------------------

  @Test
  void minImportance_excludesLessSalientMemories() {
    var salient = record(MemoryType.SEMANTIC, Map.of()).withImportance(0.8);
    var mundane = record(MemoryType.SEMANTIC, Map.of()).withImportance(0.2);
    var filter = MemoryFilter.any().minImportance(0.5);

    assertThat(filter.matches(salient)).isTrue();
    assertThat(filter.matches(mundane)).isFalse();
  }

  @Test
  void minImportance_isInclusiveAtTheThreshold() {
    var atThreshold = record(MemoryType.SEMANTIC, Map.of()).withImportance(0.5);

    assertThat(MemoryFilter.any().minImportance(0.5).matches(atThreshold)).isTrue();
  }

  // --- metadata ------------------------------------------------------------

  @Test
  void withMetadata_requiresEveryNamedPairToMatch() {
    var record = record(MemoryType.SEMANTIC, Map.of("user", "jordan", "topic", "billing"));

    assertThat(MemoryFilter.any().withMetadata("user", "jordan").matches(record)).isTrue();
    assertThat(
            MemoryFilter.any()
                .withMetadata("user", "jordan")
                .withMetadata("topic", "billing")
                .matches(record))
        .isTrue();
    assertThat(
            MemoryFilter.any()
                .withMetadata("user", "jordan")
                .withMetadata("topic", "shipping")
                .matches(record))
        .isFalse();
    assertThat(MemoryFilter.any().withMetadata("absent", "x").matches(record)).isFalse();
  }

  // --- composition ---------------------------------------------------------

  @Test
  void constraintsCombineConjunctively() {
    var record =
        MemoryRecord.create("m1", SCOPE, MemoryType.SEMANTIC, "c", Map.of("user", "jordan"), T0)
            .withImportance(0.9);
    var filter =
        MemoryFilter.any()
            .withTypeIds("semantic")
            .asOf(T1)
            .minImportance(0.5)
            .withMetadata("user", "jordan");

    assertThat(filter.matches(record)).isTrue();
    assertThat(filter.withTypeIds("episodic").matches(record)).isFalse(); // one failure is enough
  }

  @Test
  void withersReturnNewFiltersAndLeaveTheOriginalUnconstrained() {
    var base = MemoryFilter.any();

    var narrowed = base.withTypeIds("semantic").minImportance(0.7);

    assertThat(base.isUnconstrained()).isTrue();
    assertThat(narrowed.isUnconstrained()).isFalse();
  }

  // --- invariants ----------------------------------------------------------

  @Test
  void minImportance_rejectsValuesOutsideTheUnitInterval() {
    assertThatIllegalArgumentException().isThrownBy(() -> MemoryFilter.any().minImportance(1.5));
    assertThatIllegalArgumentException().isThrownBy(() -> MemoryFilter.any().minImportance(-0.1));
    assertThatIllegalArgumentException()
        .isThrownBy(() -> MemoryFilter.any().minImportance(Double.NaN));
  }

  @Test
  void withers_rejectNulls() {
    assertThatNullPointerException().isThrownBy(() -> MemoryFilter.any().validAt(null));
    assertThatNullPointerException().isThrownBy(() -> MemoryFilter.any().knownAt(null));
    assertThatNullPointerException().isThrownBy(() -> MemoryFilter.any().asOf(null));
    assertThatNullPointerException().isThrownBy(() -> MemoryFilter.any().withMetadata("k", null));
    assertThatNullPointerException()
        .isThrownBy(() -> MemoryFilter.any().withTypeIds((String[]) null));
  }

  @Test
  void matches_rejectsANullRecord() {
    assertThatNullPointerException().isThrownBy(() -> MemoryFilter.any().matches(null));
  }

  @Test
  void valueEqualityAndHashCode() {
    var a = MemoryFilter.any().withTypeIds("semantic").asOf(T1).minImportance(0.5);
    var b = MemoryFilter.any().withTypeIds("semantic").asOf(T1).minImportance(0.5);

    assertThat(a).isEqualTo(b).hasSameHashCodeAs(b);
  }

  /**
   * #293 re-review: with both axes, validity is read as known at {@code knownAt}. A claim recorded
   * after it (a retraction the system learned later) does not close the window for that reading.
   */
  @Test
  void validAtIsReadAsKnownAtWhenBothAxesAreGiven() {
    var retractedLater =
        record(MemoryType.SEMANTIC, Map.of())
            .withValidity(
                com.integrallis.memory.api.temporal.TemporalValidity.startingAt(T0, T0)
                    .invalidate(
                        com.integrallis.memory.api.temporal.InvalidationClaim.of(
                            T0,
                            com.integrallis.memory.api.temporal.InvalidationReason.RETRACTED,
                            "jordan",
                            T2)));
    assertThat(MemoryFilter.any().validAt(T1).knownAt(T1).matches(retractedLater))
        .as("as known at T1, the retraction recorded at T2 had not happened")
        .isTrue();
    assertThat(MemoryFilter.any().validAt(T1).knownAt(T3).matches(retractedLater))
        .as("as known at T3, it never held")
        .isFalse();
    assertThat(MemoryFilter.any().validAt(T1).matches(retractedLater))
        .as("validAt alone reads as known now")
        .isFalse();
  }
}
