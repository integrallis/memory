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
package com.integrallis.memory.store.vectors;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.temporal.InvalidationClaim;
import com.integrallis.memory.api.temporal.InvalidationReason;
import com.integrallis.memory.api.temporal.TemporalValidity;
import com.integrallis.vectors.core.MetadataValue;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * #494, the two review nits on #486's {@code _claims} column.
 *
 * <p>The index evaluates a filter on millisecond columns, and every rounding is meant to lean one
 * way: the index may keep a record {@link MemoryFilter#matches} drops (hydration re-checks it), and
 * must never drop one it keeps. A claim's recordedAt was floored, so a claim recorded later in the
 * same millisecond as the known-time counted as known and closed the window: the unsafe direction.
 */
class ClaimsEncodingTest {

  private static final MemoryScope USER = MemoryScope.of("acme", "jordan");
  private static final Instant BASE = Instant.parse("2026-03-05T00:00:00Z");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant T1 = Instant.parse("2026-03-02T00:00:00Z");
  private static final Instant T5 = Instant.parse("2026-03-10T00:00:00Z");

  /**
   * Offsets from {@link #BASE} in microseconds: the previous, the same and the next millisecond.
   */
  private static final long[] OFFSETS = {-1000, 0, 100, 600, 1000};

  private static Instant at(long micros) {
    return BASE.plusNanos(micros * 1000);
  }

  private static MemoryRecord record(TemporalValidity validity) {
    return MemoryRecord.create("r", USER, MemoryType.SEMANTIC, "text", Map.of(), T0)
        .withValidity(validity);
  }

  @Test
  void aClaimRecordedLaterInTheKnownTimesMillisecondDoesNotCloseTheWindow() {
    var knownAt = Instant.parse("2026-03-05T00:00:00.000100Z");
    var recorded = Instant.parse("2026-03-05T00:00:00.000600Z");
    var base = MemoryRecord.create("s", USER, MemoryType.SEMANTIC, "s", Map.of(), T0);
    var closedLater =
        base.withValidity(
            base.validity()
                .invalidate(
                    InvalidationClaim.of(T1, InvalidationReason.RETRACTED, "jordan", recorded)));
    var filter = MemoryFilter.any().validAt(T5).knownAt(knownAt);

    assertThat(filter.matches(closedLater)).isTrue();
    assertThat(MemoryFilters.matches(filter, MemoryFilters.metadataOf(closedLater)))
        .as("the index must keep what MemoryFilter.matches keeps")
        .isTrue();
  }

  /**
   * Every temporal field and both query instants at sub-millisecond offsets around one boundary:
   * the index keeps every record {@link MemoryFilter#matches} keeps, for each filter shape.
   */
  @Test
  void atEverySubMillisecondOffsetTheIndexNeverDropsARecordMatchesKeeps() {
    var checked = 0;
    var dropped = new java.util.ArrayList<String>();
    for (var validFrom : OFFSETS) {
      for (var recordedAt : OFFSETS) {
        for (var claimAt : OFFSETS) {
          if (claimAt < validFrom) {
            continue; // a claim cannot predate validFrom
          }
          for (var claimRecorded : OFFSETS) {
            var validity =
                TemporalValidity.of(at(validFrom), Instant.MAX, at(recordedAt), Instant.MAX)
                    .invalidate(
                        InvalidationClaim.of(
                            at(claimAt), InvalidationReason.RETRACTED, "w", at(claimRecorded)));
            var memory = record(validity);
            var metadata = MemoryFilters.metadataOf(memory);
            for (var validAt : OFFSETS) {
              for (var knownAt : OFFSETS) {
                for (var filter :
                    List.of(
                        MemoryFilter.any().validAt(at(validAt)),
                        MemoryFilter.any().knownAt(at(knownAt)),
                        MemoryFilter.any().validAt(at(validAt)).knownAt(at(knownAt)))) {
                  checked++;
                  if (filter.matches(memory) && !MemoryFilters.matches(filter, metadata)) {
                    dropped.add(validity + " " + filter);
                  }
                }
              }
            }
          }
        }
      }
    }
    assertThat(checked).isGreaterThan(10_000);
    assertThat(dropped).as("records the index drops but matches keeps").isEmpty();
  }

  /**
   * Claims that a claim recorded no later and closing no later already decides are redundant for
   * every known-time; 500 claims, each recorded after the last and closing after it, are one entry.
   */
  @Test
  void claimsAnEarlierClaimAlreadyDecidesAreNotStored() {
    var validity =
        MemoryRecord.create("g", USER, MemoryType.SEMANTIC, "g", Map.of(), T0).validity();
    for (var i = 0; i < 500; i++) {
      validity =
          validity.invalidate(
              InvalidationClaim.of(
                  T1.plusSeconds(i), InvalidationReason.RETRACTED, "w" + i, T1.plusSeconds(i)));
    }
    var claims = claims(record(validity));
    assertThat(claims.split(";")).hasSize(1);
  }

  /**
   * The worst case: each claim recorded later closes earlier, so every one changes some
   * known-time's answer. The column stays bounded, and for every known-time the index still keeps
   * what matches keeps; the cost of the bound is only over-inclusion, which hydration removes.
   */
  @Test
  void retroactiveClaimsAreBoundedAndTheIndexStillNeverDropsWhatMatchesKeeps() {
    var validity =
        MemoryRecord.create("w", USER, MemoryType.SEMANTIC, "w", Map.of(), T0).validity();
    var claims = 500;
    for (var i = 0; i < claims; i++) {
      validity =
          validity.invalidate(
              InvalidationClaim.of(
                  T5.minusSeconds(i), InvalidationReason.RETRACTED, "w" + i, T5.plusSeconds(i)));
    }
    var memory = record(validity);
    var metadata = MemoryFilters.metadataOf(memory);
    assertThat(claims(memory).split(";")).hasSizeLessThanOrEqualTo(16);
    for (var i = -1; i <= claims; i++) {
      var knownAt = T5.plusSeconds(i);
      for (var j = 0; j <= claims; j += 7) {
        var filter = MemoryFilter.any().validAt(T5.minusSeconds(j)).knownAt(knownAt);
        if (filter.matches(memory)) {
          assertThat(MemoryFilters.matches(filter, metadata)).as(filter.toString()).isTrue();
        }
      }
    }
    // The newest knowledge is what is kept: as known now, the earliest closure is exact.
    var now = T5.plusSeconds(claims);
    var closedBefore = T5.minusSeconds(claims - 1);
    assertThat(MemoryFilters.validToKnownAt(metadata, MemoryFilters.epochMillis(now)))
        .isEqualTo(MemoryFilters.epochMillis(closedBefore));
  }

  private static String claims(MemoryRecord memory) {
    return ((MetadataValue.Str) MemoryFilters.metadataOf(memory).get(MemoryFilters.CLAIMS)).value();
  }
}
