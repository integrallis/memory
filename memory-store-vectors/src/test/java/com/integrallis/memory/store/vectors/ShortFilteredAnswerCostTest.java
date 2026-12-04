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
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Map;
import java.util.Random;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Review of #495: a filter that matches fewer than k records, or none, in a segment too large for
 * the selective exact path. A short answer must not be read as exhaustion (#494), but doubling the
 * fetch until a pass reads half the collection took about log2(physical / k) engine passes (11 in
 * the review's probe, about 70 ms against 45 ms before). The engine gets at most one widening;
 * after that the filter's candidates are scanned exactly.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ShortFilteredAnswerCostTest {

  private static final int DIMENSION = 16;
  private static final int RECORDS = 20_000;
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final MemoryScope BIG = MemoryScope.of("big", "seg");
  private static final MemoryScope OTHER = MemoryScope.of("other", "seg");

  /** One pass, and at most one widening of it. */
  private static final long MAX_ENGINE_SEARCHES = 2;

  private VectorCollectionIndex index;
  private BruteForceVectorIndex exact;
  private float[] query;

  @BeforeAll
  void seed() {
    var random = new Random(3);
    index = VectorCollectionIndex.inMemory(DIMENSION);
    exact = new BruteForceVectorIndex(DIMENSION);
    for (var i = 0; i < RECORDS; i++) {
      // Half the collection in BIG: too many for the selective exact path.
      var scope = i % 2 == 0 ? BIG : OTHER;
      // Five rare records, so one filter matches fewer than k without matching none.
      var type = i % 4000 == 0 ? "rare" : "semantic";
      var record = MemoryRecord.create("r" + i, scope, type, "x" + i, Map.of(), T0);
      var v = gaussian(random);
      index.upsert(record, v);
      exact.upsert(record, v);
    }
    index.commit();
    query = gaussian(random);
  }

  @AfterAll
  void close() {
    index.close();
    exact.close();
  }

  private static float[] gaussian(Random random) {
    var v = new float[DIMENSION];
    for (var d = 0; d < DIMENSION; d++) {
      v[d] = (float) random.nextGaussian();
    }
    return v;
  }

  Stream<Arguments> cases() {
    var out = new ArrayList<Arguments>();
    for (var k : new int[] {10, 100}) {
      out.add(
          Arguments.of("type matches none", MemoryFilter.any().inScope(BIG).withTypeIds("x"), k));
      out.add(
          Arguments.of(
              "metadata matches none", MemoryFilter.any().inScope(BIG).withMetadata("k", "v"), k));
      out.add(
          Arguments.of(
              "valid before every record",
              MemoryFilter.any().inScope(BIG).validAt(T0.minusSeconds(10)),
              k));
      out.add(
          Arguments.of(
              "fewer than k match", MemoryFilter.any().inScope(BIG).withTypeIds("rare"), k));
      out.add(Arguments.of("no scope, matches none", MemoryFilter.any().withTypeIds("x"), k));
    }
    return out.stream();
  }

  @ParameterizedTest(name = "{0} k={2}")
  @MethodSource("cases")
  void aShortFilteredAnswerIsExactWithinTwoEnginePasses(String name, MemoryFilter filter, int k) {
    var expected = exact.search(query, k, filter);
    index.resetSearchWork();
    var actual = index.search(query, k, filter);

    assertThat(actual).as(name).isEqualTo(expected);
    assertThat(index.engineSearches())
        .as("engine passes, %s k=%d", name, k)
        .isLessThanOrEqualTo(MAX_ENGINE_SEARCHES);
    assertThat(index.recordsScanned()).as("records scanned").isLessThanOrEqualTo(RECORDS);
  }
}
