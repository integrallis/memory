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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Recall's order with recency on is one order whatever {@code k} asks for (#699): the result for
 * fewer records is a prefix of the result for more, so pages cut from recalls of {@code offset +
 * limit} partition it. Recall used to re-sort its first {@code k} hits by the recency blend, so a
 * recent record just below {@code k} jumped to the top of a larger window and pages repeated and
 * skipped records.
 */
class RecencyPagingRecallTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "paging");
  private static final Instant NOW = Instant.parse("2026-06-01T00:00:00Z");
  private static final float[] QUERY = {1, 0, 0, 0};

  private final List<MemoryStore> stores = new ArrayList<>();

  @AfterEach
  void tearDown() {
    stores.forEach(MemoryStore::close);
  }

  private MemoryStore store(RetrievalSettings settings) {
    var store =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(4),
            new Bm25TextIndex(),
            settings);
    stores.add(store);
    return store;
  }

  /** {@code id} at cosine {@code cos} to the query, recorded {@code daysAgo} before now. */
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

  /** Eight records, most relevant first; the old ones lead and new ones sit just below them. */
  private static void seedEight(MemoryStore store) {
    seed(store, "a", 1.00, 400);
    seed(store, "b", 0.97, 400);
    seed(store, "c", 0.95, 0);
    seed(store, "d", 0.93, 400);
    seed(store, "e", 0.91, 0);
    seed(store, "f", 0.89, 400);
    seed(store, "g", 0.87, 0);
    seed(store, "h", 0.85, 400);
  }

  private static List<String> recall(MemoryStore store, int k) {
    return store.recall(SCOPE, "note", QUERY, k, MemoryFilter.any(), NOW, false).stream()
        .map(MemoryRecord::id)
        .toList();
  }

  @Test
  void withRecencyOnTheResultForFewerIsAPrefixOfTheResultForMore() {
    var store = store(RetrievalSettings.defaults().semanticOnly().withRecency(0.8));
    seedEight(store);
    var eight = recall(store, 8);
    assertThat(eight).hasSize(8).doesNotHaveDuplicates();
    assertThat(eight.indexOf("c"))
        .as("recency still acts: the new c ranks above the older, more relevant b: %s", eight)
        .isLessThan(eight.indexOf("b"));
    for (var k = 1; k < 8; k++) {
      assertThat(recall(store, k)).as("k=%d against %s", k, eight).isEqualTo(eight.subList(0, k));
    }
  }

  @Test
  void pagesConcatenateToTheLargerRecall() {
    var store = store(RetrievalSettings.defaults().semanticOnly().withRecency(0.8));
    seedEight(store);
    var six = recall(store, 6);
    var paged = new ArrayList<String>();
    for (var offset = 0; offset < 6; offset += 2) {
      var window = recall(store, offset + 2);
      paged.addAll(window.subList(Math.min(offset, window.size()), window.size()));
    }
    assertThat(paged).isEqualTo(six);
  }

  /**
   * The bound that makes the order one order: place n is chosen among the first {@code n +} {@link
   * MemoryStore#RECENCY_LOOKAHEAD} hits by relevance, so the newest record at relevance rank 12,
   * behind eleven old ones, cannot take place 1 or 2 (which see ranks 1-10 and 1-11) and takes
   * place 3, whatever {@code k} is.
   */
  @Test
  void aRecordRisesAtMostTheLookaheadAboveItsRelevanceRank() {
    var store = store(RetrievalSettings.defaults().semanticOnly().withRecency(0.8));
    var ids = "abcdefghijk".chars().mapToObj(c -> String.valueOf((char) c)).toList();
    for (var i = 0; i < ids.size(); i++) {
      seed(store, ids.get(i), 1.0 - 0.005 * i, 400);
    }
    seed(store, "new", 1.0 - 0.005 * ids.size(), 0);
    assertThat(MemoryStore.RECENCY_LOOKAHEAD).isEqualTo(9);
    var twelve = recall(store, 12);
    assertThat(twelve.indexOf("new")).as("%s", twelve).isEqualTo(2);
    assertThat(recall(store, 3)).isEqualTo(twelve.subList(0, 3));
    assertThat(recall(store, 2)).doesNotContain("new");
  }

  /**
   * The default hybrid retrieval, fused by reciprocal rank (review of #719): each retriever's depth
   * grows with k, and fusing deeper rankings used to reorder the first places, so recalls of
   * different k were not prefixes of one order. Two hundred records whose order by words is their
   * order by meaning shifted by sixty: r160 leads by words and is sixty-first by meaning, r100
   * leads by meaning and is far down by words, so a deeper fetch adds r160's second contribution.
   */
  @Test
  void hybridRecallIsAPrefixAtEveryKWhenTheRankingsDisagree() {
    var store = store(RetrievalSettings.defaults());
    for (var i = 0; i < 200; i++) {
      var id = "r" + (100 + i);
      var cos = 1.0 - 0.002 * i;
      var sin = Math.sqrt(1 - cos * cos);
      var axis = 1 + Math.floorMod(id.hashCode(), 3);
      var vector = new float[] {(float) cos, 0, 0, 0};
      vector[axis] = (float) sin;
      // One mention of the query word; the shorter the text, the better BM25 ranks it.
      store.remember(
          MemoryRecord.create(
              id,
              SCOPE,
              MemoryType.SEMANTIC,
              "key " + id + " " + "filler ".repeat(Math.floorMod(i - 60, 200)),
              Map.of(),
              NOW.minus(Duration.ofDays(400))),
          vector);
    }
    var deepest =
        store.recall(SCOPE, "key", QUERY, 24, MemoryFilter.any(), NOW, false).stream()
            .map(MemoryRecord::id)
            .toList();
    assertThat(deepest).hasSize(24).doesNotHaveDuplicates();
    for (var k = 1; k < 24; k++) {
      assertThat(
              store.recall(SCOPE, "key", QUERY, k, MemoryFilter.any(), NOW, false).stream()
                  .map(MemoryRecord::id)
                  .toList())
          .as("k=%d against %s", k, deepest)
          .isEqualTo(deepest.subList(0, k));
    }
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(ints = {1, 60})
  void hybridRecallWithMixedAgesKeepsTheSamePrefix(int smoothing) {
    var store = store(RetrievalSettings.defaults().withRecency(0.8).withFusionSmoothing(smoothing));
    var ages = new java.util.Random(731);
    for (var i = 0; i < 200; i++) {
      var id = "r" + (100 + i);
      var cos = 1.0 - 0.002 * i;
      var sin = Math.sqrt(1 - cos * cos);
      var axis = 1 + Math.floorMod(id.hashCode(), 3);
      var vector = new float[] {(float) cos, 0, 0, 0};
      vector[axis] = (float) sin;
      // One mention of the query word; the shorter the text, the better BM25 ranks it.
      store.remember(
          MemoryRecord.create(
              id,
              SCOPE,
              MemoryType.SEMANTIC,
              "key " + id + " " + "filler ".repeat(Math.floorMod(i - 60, 200)),
              Map.of(),
              NOW.minus(Duration.ofDays(ages.nextInt(60)))),
          vector);
    }
    var deepest =
        store.recall(SCOPE, "key", QUERY, 24, MemoryFilter.any(), NOW, false).stream()
            .map(MemoryRecord::id)
            .toList();
    assertThat(deepest).hasSize(24).doesNotHaveDuplicates();
    for (var k = 1; k < 24; k++) {
      assertThat(
              store.recall(SCOPE, "key", QUERY, k, MemoryFilter.any(), NOW, false).stream()
                  .map(MemoryRecord::id)
                  .toList())
          .as("k=%d against %s", k, deepest)
          .isEqualTo(deepest.subList(0, k));
    }
  }

  @Test
  void withRecencyOffTheOrderIsRelevanceAndStillPrefixes() {
    var store = store(RetrievalSettings.defaults().semanticOnly().withoutRecency());
    seedEight(store);
    var eight = recall(store, 8);
    assertThat(eight).containsExactly("a", "b", "c", "d", "e", "f", "g", "h");
    for (var k = 1; k < 8; k++) {
      assertThat(recall(store, k)).isEqualTo(eight.subList(0, k));
    }
  }
}
