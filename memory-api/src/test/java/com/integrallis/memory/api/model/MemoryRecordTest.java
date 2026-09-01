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

import com.integrallis.memory.api.temporal.TemporalValidity;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Specification for {@link MemoryRecord}, the immutable central memory entity. */
class MemoryRecordTest {

  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant T1 = Instant.parse("2026-04-01T00:00:00Z");
  private static final Instant T2 = Instant.parse("2026-06-01T00:00:00Z");
  private static final Instant T3 = Instant.parse("2026-09-01T00:00:00Z");

  @Test
  void create_initializesLifecycleAndOpenValidity() {
    var r = MemoryRecord.create("m1", MemoryType.SEMANTIC, "content", Map.of("k", "v"), T0);

    assertThat(r.id()).isEqualTo("m1");
    assertThat(r.type()).isEqualTo(MemoryType.SEMANTIC);
    assertThat(r.content()).isEqualTo("content");
    assertThat(r.metadata()).containsEntry("k", "v");
    assertThat(r.accessCount()).isZero();
    assertThat(r.lastAccessedAt()).isEqualTo(T0);
    assertThat(r.createdAt()).isEqualTo(T0);
    assertThat(r.validity().isOpenValidity()).isTrue();
    assertThat(r.validity().isCurrentRecord()).isTrue();
  }

  @Test
  void withAccess_incrementsCountAndUpdatesTimestamp_immutably() {
    var r = MemoryRecord.create("m1", MemoryType.SEMANTIC, "c", Map.of(), T0);

    var accessed = r.withAccess(T1);

    assertThat(accessed.accessCount()).isEqualTo(1);
    assertThat(accessed.lastAccessedAt()).isEqualTo(T1);
    assertThat(r.accessCount()).isZero(); // original unchanged
    assertThat(r.lastAccessedAt()).isEqualTo(T0);
  }

  @Test
  void withAccess_accumulatesAcrossReads() {
    var r =
        MemoryRecord.create("m1", MemoryType.SEMANTIC, "c", Map.of(), T0)
            .withAccess(T1)
            .withAccess(T2);

    assertThat(r.accessCount()).isEqualTo(2);
    assertThat(r.lastAccessedAt()).isEqualTo(T2);
  }

  @Test
  void invalidate_closesRealWorldValidity_immutably() {
    var r = MemoryRecord.create("e1", MemoryType.ENTITY, "lives in Denver", Map.of(), T0);

    var closed = r.invalidate(T2);

    assertThat(closed.validity().isValidAt(T1)).isTrue(); // was true before the change
    assertThat(closed.validity().isValidAt(T3)).isFalse(); // not true now
    assertThat(r.validity().isValidAt(T3)).isTrue(); // original unchanged
  }

  @Test
  void supersede_closesTheTransactionTimeline() {
    var r = MemoryRecord.create("m1", MemoryType.SEMANTIC, "c", Map.of(), T0);

    var superseded = r.supersede(T2);

    assertThat(superseded.validity().wasKnownAt(T1)).isTrue();
    assertThat(superseded.validity().wasKnownAt(T3)).isFalse();
    assertThat(r.validity().isCurrentRecord()).isTrue(); // original unchanged
  }

  @Test
  void holdsAt_delegatesToValidity() {
    var r = MemoryRecord.create("m1", MemoryType.SEMANTIC, "c", Map.of(), T0);

    assertThat(r.holdsAt(T1, T1)).isTrue();
    assertThat(r.holdsAt(T0.minusSeconds(1), T1)).isFalse(); // before it was valid
  }

  @Test
  void metadata_isDefensivelyCopiedAndUnmodifiable() {
    var source = new HashMap<String, String>();
    source.put("k", "v");
    var r = MemoryRecord.create("m1", MemoryType.SEMANTIC, "c", source, T0);

    source.put("k2", "v2"); // mutating the source must not leak in

    assertThat(r.metadata()).hasSize(1).containsEntry("k", "v");
    assertThatThrownBy(() -> r.metadata().put("x", "y"))
        .isInstanceOf(UnsupportedOperationException.class);
  }

  @Test
  void create_rejectsBlankId() {
    assertThatIllegalArgumentException()
        .isThrownBy(() -> MemoryRecord.create("  ", MemoryType.SEMANTIC, "c", Map.of(), T0));
  }

  @Test
  void create_rejectsNullType() {
    assertThatNullPointerException()
        .isThrownBy(() -> MemoryRecord.create("m1", null, "c", Map.of(), T0));
  }

  @Test
  void construction_rejectsNegativeAccessCount() {
    var validity = TemporalValidity.startingAt(T0, T0);

    assertThatIllegalArgumentException()
        .isThrownBy(
            () -> new MemoryRecord("m1", MemoryType.SEMANTIC, "c", Map.of(), validity, T0, -1L));
  }

  @Test
  void valueEqualityAndHashCode() {
    var a = MemoryRecord.create("m1", MemoryType.SEMANTIC, "c", Map.of("k", "v"), T0);
    var b = MemoryRecord.create("m1", MemoryType.SEMANTIC, "c", Map.of("k", "v"), T0);

    assertThat(a).isEqualTo(b).hasSameHashCodeAs(b);
  }
}
