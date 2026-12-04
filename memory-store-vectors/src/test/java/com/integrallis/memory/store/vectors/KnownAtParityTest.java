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
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * #293 re-review: with a known-time, the vectors index's exact path ({@link MemoryFilters#matches}
 * over a document's metadata) reads validity as known then, exactly as {@link MemoryFilter#matches}
 * does on the record, and a search agrees with {@link BruteForceVectorIndex}, which uses the
 * latter. Records are closed by claims recorded before, between and after the instants asked about.
 */
class KnownAtParityTest {

  private static final MemoryScope USER = MemoryScope.of("acme", "jordan");
  private static final Instant D1 = Instant.parse("2026-01-01T00:00:00Z");

  private static Instant day(int n) {
    return D1.plusSeconds(86_400L * n);
  }

  /** Every combination of a valid-from and up to two claims (at, recorded) on a ten-day grid. */
  private static List<MemoryRecord> records() {
    var out = new ArrayList<MemoryRecord>();
    var n = 0;
    for (int from = 0; from <= 2; from++) {
      for (int at = from; at <= 6; at += 2) {
        for (int recorded = 1; recorded <= 9; recorded += 4) {
          var validity = TemporalValidity.startingAt(day(from), day(0));
          validity =
              validity.invalidate(
                  InvalidationClaim.of(
                      day(at), InvalidationReason.RETRACTED, "jordan", day(recorded)));
          if (n % 3 == 0) {
            validity =
                validity.invalidate(
                    InvalidationClaim.of(
                        day(at + 2), InvalidationReason.EXPIRED, "jordan", day(recorded - 1)));
          }
          out.add(
              MemoryRecord.create(
                      "r" + n, USER, MemoryType.SEMANTIC, "memory " + n, Map.of(), day(from))
                  .withValidity(validity));
          n++;
        }
      }
      out.add(
          MemoryRecord.create("open" + from, USER, MemoryType.SEMANTIC, "open", Map.of(), day(from))
              .withValidity(TemporalValidity.startingAt(day(from), day(0))));
    }
    return out;
  }

  private static List<MemoryFilter> filters() {
    var out = new ArrayList<MemoryFilter>();
    for (int valid = 0; valid <= 9; valid++) {
      out.add(MemoryFilter.any().validAt(day(valid)).inScope(USER));
      for (int known = 0; known <= 10; known += 2) {
        out.add(MemoryFilter.any().validAt(day(valid)).knownAt(day(known)).inScope(USER));
      }
    }
    return out;
  }

  @Test
  void theExactPathReadsValidityAsKnownThenLikeTheRecordFilter() {
    for (var record : records()) {
      var metadata = MemoryFilters.metadataOf(record);
      for (var filter : filters()) {
        assertThat(MemoryFilters.matches(filter, metadata))
            .as("%s with %s", record.validity(), filter)
            .isEqualTo(filter.matches(record));
      }
    }
  }

  @Test
  void aKnownTimeSearchAgreesWithTheBruteForceIndex() {
    var records = records();
    try (var vectors = VectorCollectionIndex.inMemory(4);
        var brute = new BruteForceVectorIndex(4)) {
      for (int i = 0; i < records.size(); i++) {
        var vector = new float[] {1f, 0.01f * (i + 1), 0.002f * i, 0};
        vectors.upsert(records.get(i), vector);
        brute.upsert(records.get(i), vector);
      }
      vectors.commit();
      var query = new float[] {1, 0, 0, 0};
      for (var filter : filters()) {
        for (int k : new int[] {1, 3, 10}) {
          assertThat(ids(vectors.search(query, k, filter)))
              .as("k=%d %s", k, filter)
              .isEqualTo(ids(brute.search(query, k, filter)));
        }
      }
    }
  }

  private static List<String> ids(List<com.integrallis.memory.api.query.ScoredId> hits) {
    return hits.stream().map(com.integrallis.memory.api.query.ScoredId::id).toList();
  }
}
