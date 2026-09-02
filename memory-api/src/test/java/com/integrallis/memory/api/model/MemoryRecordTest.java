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
import static org.assertj.core.api.Assertions.assertThatNullPointerException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

import com.integrallis.memory.api.security.AccessPolicy;
import com.integrallis.memory.api.temporal.TemporalValidity;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Specification for {@link MemoryRecord}, the immutable central memory entity. */
class MemoryRecordTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant T1 = Instant.parse("2026-04-01T00:00:00Z");
  private static final Instant T2 = Instant.parse("2026-06-01T00:00:00Z");
  private static final Instant T3 = Instant.parse("2026-09-01T00:00:00Z");

  private static MemoryRecord semantic(String id, String content) {
    return MemoryRecord.create(id, SCOPE, MemoryType.SEMANTIC, content, Map.of(), T0);
  }

  // --- creation -------------------------------------------------------------

  @Test
  void create_initializesLifecycleAndOpenValidity() {
    var r = MemoryRecord.create("m1", SCOPE, MemoryType.SEMANTIC, "content", Map.of("k", "v"), T0);

    assertThat(r.id()).isEqualTo("m1");
    assertThat(r.typeId()).isEqualTo("semantic");
    assertThat(r.content()).isEqualTo("content");
    assertThat(r.metadata()).containsEntry("k", "v");
    assertThat(r.accessCount()).isZero();
    assertThat(r.lastAccessedAt()).isEqualTo(T0);
    assertThat(r.createdAt()).isEqualTo(T0);
    assertThat(r.validity().isOpenValidity()).isTrue();
    assertThat(r.validity().isCurrentRecord()).isTrue();
  }

  @Test
  void create_defaultsImportanceToNeutralAndStrengthToOne() {
    var r = semantic("m1", "c");

    assertThat(r.importance()).isCloseTo(MemoryRecord.DEFAULT_IMPORTANCE, within(1e-9));
    assertThat(r.strength()).isCloseTo(1.0, within(1e-9));
  }

  @Test
  void create_acceptsACustomTypeId_soVerticalsCanRegisterTheirOwn() {
    var r = MemoryRecord.create("c1", SCOPE, "clinical-finding", "elevated BP", Map.of(), T0);

    assertThat(r.typeId()).isEqualTo("clinical-finding");
    assertThat(MemoryType.isBuiltIn(r.typeId())).isFalse();
  }

  // --- access / strength ----------------------------------------------------

  @Test
  void withAccess_incrementsCountAndStrength_andUpdatesTimestamp_immutably() {
    var r = semantic("m1", "c");

    var accessed = r.withAccess(T1);

    assertThat(accessed.accessCount()).isEqualTo(1);
    assertThat(accessed.lastAccessedAt()).isEqualTo(T1);
    // MemoryBank spacing effect: recall strengthens the memory (S <- S + 1).
    assertThat(accessed.strength()).isCloseTo(2.0, within(1e-9));

    assertThat(r.accessCount()).isZero(); // original unchanged
    assertThat(r.strength()).isCloseTo(1.0, within(1e-9));
  }

  @Test
  void withAccess_accumulatesAcrossReads() {
    var r = semantic("m1", "c").withAccess(T1).withAccess(T2);

    assertThat(r.accessCount()).isEqualTo(2);
    assertThat(r.lastAccessedAt()).isEqualTo(T2);
    assertThat(r.strength()).isCloseTo(3.0, within(1e-9));
  }

  @Test
  void withImportance_replacesImportance_immutably() {
    var r = semantic("m1", "c");

    var important = r.withImportance(0.9);

    assertThat(important.importance()).isCloseTo(0.9, within(1e-9));
    assertThat(r.importance()).isCloseTo(MemoryRecord.DEFAULT_IMPORTANCE, within(1e-9));
  }

  // --- content hash (the dedup key) ----------------------------------------

  @Test
  void contentHash_isStableAcrossTimestampsAndAccessState() {
    var a = semantic("m1", "the same content");
    var b = a.withAccess(T1).withAccess(T2).withImportance(0.9).invalidate(T3);

    // The hash covers content fields only — never timestamps, access, importance, or validity.
    assertThat(b.contentHash()).isEqualTo(a.contentHash());
  }

  @Test
  void contentHash_isIndependentOfRecordIdButDependsOnTypeContentAndMetadata() {
    var base = MemoryRecord.create("m1", SCOPE, MemoryType.SEMANTIC, "c", Map.of("k", "v"), T0);

    var differentId =
        MemoryRecord.create("m2", SCOPE, MemoryType.SEMANTIC, "c", Map.of("k", "v"), T0);
    var differentType =
        MemoryRecord.create("m1", SCOPE, MemoryType.EPISODIC, "c", Map.of("k", "v"), T0);
    var differentContent =
        MemoryRecord.create("m1", SCOPE, MemoryType.SEMANTIC, "d", Map.of("k", "v"), T0);
    var differentMetadata =
        MemoryRecord.create("m1", SCOPE, MemoryType.SEMANTIC, "c", Map.of("k", "w"), T0);

    assertThat(differentId.contentHash()).isEqualTo(base.contentHash());
    assertThat(differentType.contentHash()).isNotEqualTo(base.contentHash());
    assertThat(differentContent.contentHash()).isNotEqualTo(base.contentHash());
    assertThat(differentMetadata.contentHash()).isNotEqualTo(base.contentHash());
  }

  @Test
  void contentHash_isIndependentOfMetadataIterationOrder() {
    var one = new LinkedHashMap<String, String>();
    one.put("a", "1");
    one.put("b", "2");
    var other = new LinkedHashMap<String, String>();
    other.put("b", "2");
    other.put("a", "1");

    var first = MemoryRecord.create("m1", SCOPE, MemoryType.SEMANTIC, "c", one, T0);
    var second = MemoryRecord.create("m1", SCOPE, MemoryType.SEMANTIC, "c", other, T0);

    assertThat(first.contentHash()).isEqualTo(second.contentHash());
  }

  @Test
  void contentHash_isUnambiguousAcrossFieldBoundaries() {
    var a = MemoryRecord.create("m1", SCOPE, "type", "ab", Map.of(), T0);
    var b = MemoryRecord.create("m1", SCOPE, "typea", "b", Map.of(), T0);

    assertThat(a.contentHash()).isNotEqualTo(b.contentHash());
  }

  @Test
  void contentHash_isALowercaseSha256Hex() {
    assertThat(semantic("m1", "c").contentHash()).matches("[0-9a-f]{64}");
  }

  // --- bi-temporal transitions ---------------------------------------------

  @Test
  void invalidate_closesRealWorldValidity_immutably() {
    var r = MemoryRecord.create("e1", SCOPE, MemoryType.ENTITY, "lives in Denver", Map.of(), T0);

    var closed = r.invalidate(T2);

    assertThat(closed.validity().isValidAt(T1)).isTrue(); // was true before the change
    assertThat(closed.validity().isValidAt(T3)).isFalse(); // not true now
    assertThat(r.validity().isValidAt(T3)).isTrue(); // original unchanged
  }

  @Test
  void supersede_closesTheTransactionTimeline() {
    var r = semantic("m1", "c");

    var superseded = r.supersede(T2);

    assertThat(superseded.validity().wasKnownAt(T1)).isTrue();
    assertThat(superseded.validity().wasKnownAt(T3)).isFalse();
    assertThat(r.validity().isCurrentRecord()).isTrue(); // original unchanged
  }

  @Test
  void holdsAt_delegatesToValidity() {
    var r = semantic("m1", "c");

    assertThat(r.holdsAt(T1, T1)).isTrue();
    assertThat(r.holdsAt(T0.minusSeconds(1), T1)).isFalse(); // before it was valid
  }

  // --- invariants -----------------------------------------------------------

  @Test
  void metadata_isDefensivelyCopiedAndUnmodifiable() {
    var source = new HashMap<String, String>();
    source.put("k", "v");
    var r = MemoryRecord.create("m1", SCOPE, MemoryType.SEMANTIC, "c", source, T0);

    source.put("k2", "v2"); // mutating the source must not leak in

    assertThat(r.metadata()).hasSize(1).containsEntry("k", "v");
    assertThatThrownBy(() -> r.metadata().put("x", "y"))
        .isInstanceOf(UnsupportedOperationException.class);
  }

  @Test
  void create_rejectsBlankIdAndBlankTypeId() {
    assertThatIllegalArgumentException()
        .isThrownBy(() -> MemoryRecord.create("  ", SCOPE, MemoryType.SEMANTIC, "c", Map.of(), T0));
    assertThatIllegalArgumentException()
        .isThrownBy(() -> MemoryRecord.create("m1", SCOPE, "  ", "c", Map.of(), T0));
  }

  @Test
  void create_rejectsNullType() {
    assertThatNullPointerException()
        .isThrownBy(() -> MemoryRecord.create("m1", SCOPE, (MemoryType) null, "c", Map.of(), T0));
  }

  @Test
  void construction_rejectsNegativeAccessCount() {
    var validity = TemporalValidity.startingAt(T0, T0);

    assertThatIllegalArgumentException()
        .isThrownBy(
            () ->
                new MemoryRecord(
                    "m1",
                    SCOPE,
                    "semantic",
                    "c",
                    Map.of(),
                    validity,
                    T0,
                    -1L,
                    0.5,
                    AccessPolicy.defaults()));
  }

  @Test
  void construction_rejectsImportanceOutsideUnitInterval() {
    var validity = TemporalValidity.startingAt(T0, T0);

    assertThatIllegalArgumentException()
        .isThrownBy(
            () ->
                new MemoryRecord(
                    "m1",
                    SCOPE,
                    "semantic",
                    "c",
                    Map.of(),
                    validity,
                    T0,
                    0L,
                    1.5,
                    AccessPolicy.defaults()));
    assertThatIllegalArgumentException()
        .isThrownBy(
            () ->
                new MemoryRecord(
                    "m1",
                    SCOPE,
                    "semantic",
                    "c",
                    Map.of(),
                    validity,
                    T0,
                    0L,
                    Double.NaN,
                    AccessPolicy.defaults()));
  }

  @Test
  void valueEqualityAndHashCode() {
    var a = MemoryRecord.create("m1", SCOPE, MemoryType.SEMANTIC, "c", Map.of("k", "v"), T0);
    var b = MemoryRecord.create("m1", SCOPE, MemoryType.SEMANTIC, "c", Map.of("k", "v"), T0);

    assertThat(a).isEqualTo(b).hasSameHashCodeAs(b);
  }
}
