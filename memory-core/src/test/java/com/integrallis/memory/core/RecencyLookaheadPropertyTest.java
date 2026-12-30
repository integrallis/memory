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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * The measurement seam of #723: {@code memory.bench.recencyLookahead}, read when a store is built,
 * replaces {@link MemoryStore#RECENCY_LOOKAHEAD} on every path that uses it (placement and each
 * retriever's fetch depth), so the benchmark can run lookahead arms without recompiling. Unset, the
 * store places with the constant.
 *
 * <p>The fixture is {@code RecencyPagingRecallTest}'s bound: eleven old records by relevance, then
 * the newest at relevance rank 12, which out-scores every old one once it is inside a place's
 * lookahead. Place n sees ranks 1 to n + lookahead, so the new record takes place {@code max(1, 12
 * - lookahead)}.
 */
class RecencyLookaheadPropertyTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "lookahead");
  private static final Instant NOW = Instant.parse("2026-06-01T00:00:00Z");
  private static final float[] QUERY = {1, 0, 0, 0};

  @AfterEach
  void clearProperty() {
    System.clearProperty(MemoryStore.RECENCY_LOOKAHEAD_PROPERTY);
  }

  private static MemoryStore seeded() {
    var store =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(4),
            new Bm25TextIndex(),
            RetrievalSettings.defaults().semanticOnly());
    var ids = "abcdefghijk".chars().mapToObj(c -> String.valueOf((char) c)).toList();
    for (var i = 0; i < ids.size(); i++) {
      seed(store, ids.get(i), 1.0 - 0.005 * i, 400);
    }
    seed(store, "new", 1.0 - 0.005 * ids.size(), 0);
    return store;
  }

  private static void seed(MemoryStore store, String id, double cos, int daysAgo) {
    var sin = Math.sqrt(1 - cos * cos);
    var axis = 1 + Math.floorMod(id.hashCode(), 3);
    var vector = new float[] {(float) cos, 0, 0, 0};
    vector[axis] = (float) sin;
    store.remember(
        MemoryRecord.create(
            id,
            SCOPE,
            MemoryType.SEMANTIC,
            "note " + id,
            Map.of(),
            NOW.minus(Duration.ofDays(daysAgo))),
        vector);
  }

  private static List<String> recall(MemoryStore store, int k) {
    return store.recall(SCOPE, "note", QUERY, k, MemoryFilter.any(), NOW, false).stream()
        .map(MemoryRecord::id)
        .toList();
  }

  /** Where the new record lands in a recall of twelve under {@code lookahead}, or unset. */
  private static int placeOfNew(String lookahead) {
    if (lookahead == null) {
      System.clearProperty(MemoryStore.RECENCY_LOOKAHEAD_PROPERTY);
    } else {
      System.setProperty(MemoryStore.RECENCY_LOOKAHEAD_PROPERTY, lookahead);
    }
    try (var store = seeded()) {
      var twelve = recall(store, 12);
      assertThat(twelve).hasSize(12).doesNotHaveDuplicates();
      // The order is one order under every lookahead: each smaller recall is a prefix.
      for (var k = 1; k < 12; k++) {
        assertThat(recall(store, k))
            .as("lookahead %s, k=%d against %s", lookahead, k, twelve)
            .isEqualTo(twelve.subList(0, k));
      }
      return twelve.indexOf("new") + 1;
    }
  }

  @Test
  void unsetPlacesWithTheConstant() {
    assertThat(MemoryStore.RECENCY_LOOKAHEAD).isEqualTo(9);
    assertThat(placeOfNew(null)).isEqualTo(3);
    assertThat(placeOfNew("9")).isEqualTo(3);
  }

  @Test
  void theLookaheadBoundsHowFarARecordRises() {
    assertThat(placeOfNew("0")).as("lookahead 0 is relevance order").isEqualTo(12);
    assertThat(placeOfNew("3")).isEqualTo(9);
    assertThat(placeOfNew("4")).isEqualTo(8);
    assertThat(placeOfNew("19")).isEqualTo(1);
    assertThat(placeOfNew("27")).isEqualTo(1);
  }

  /**
   * The fetch depth follows the lookahead too: a recall of two under lookahead 27 must see rank 12
   * to place the new record first, which the constant's depth ({@code 2 + 9}) does not reach.
   */
  @Test
  void eachRetrieverFetchesTheLookaheadBelowASmallK() {
    System.setProperty(MemoryStore.RECENCY_LOOKAHEAD_PROPERTY, "27");
    try (var store = seeded()) {
      assertThat(recall(store, 2)).first().isEqualTo("new");
    }
  }

  @Test
  void anInvalidLookaheadFailsTheStoreRatherThanRunningTheDefault() {
    System.setProperty(MemoryStore.RECENCY_LOOKAHEAD_PROPERTY, "-1");
    assertThatThrownBy(RecencyLookaheadPropertyTest::seeded)
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("memory.bench.recencyLookahead");
    System.setProperty(MemoryStore.RECENCY_LOOKAHEAD_PROPERTY, "nine");
    assertThatThrownBy(RecencyLookaheadPropertyTest::seeded)
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("memory.bench.recencyLookahead");
  }
}
