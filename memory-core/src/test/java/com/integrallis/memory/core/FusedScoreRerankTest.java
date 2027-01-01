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
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Hybrid recall re-ranks fused places by fused score (#844). {@code fuseByPlace} gives place n the
 * fused score summed over only the first {@code n x perPlace} entries of each ranking, so fused
 * scores are not monotone in place. Recall then places each result from a window of {@link
 * MemoryStore#FUSED_RERANK_WINDOW} fused places by that score. This was a side effect of the
 * recency lookahead; it is now a named step with its own window, measured to help MRR on
 * LongMemEval-S and LoCoMo (#723's record), and it does not depend on recency or on the lookahead.
 *
 * <p>The fixture is {@code RecencyPagingRecallTest}'s disagreement: 200 records whose lexical order
 * is their semantic order shifted by 13, ages mixed. The expected lists were recorded from
 * origin/main {@code 29eb00e0} before the change, so they pin the behaviour the measurements were
 * taken with.
 */
class FusedScoreRerankTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "rerank");
  private static final Instant NOW = Instant.parse("2026-06-01T00:00:00Z");
  private static final float[] QUERY = {1, 0, 0, 0};

  /** Lexical order is semantic order shifted by this many places. */
  private static final int SHIFT = 13;

  /** origin/main 29eb00e0: hybrid, recency off, recall of twelve. */
  private static final List<String> HYBRID_OFF_12 =
      List.of(
          "r100", "r113", "r114", "r101", "r115", "r116", "r102", "r117", "r103", "r118", "r119",
          "r104");

  /** origin/main 29eb00e0: hybrid, recency at 0.80, recall of twelve. */
  private static final List<String> HYBRID_ON_12 =
      List.of(
          "r100", "r113", "r114", "r101", "r115", "r102", "r103", "r116", "r117", "r104", "r118",
          "r119");

  /**
   * origin/main 29eb00e0: the same fixture in plain fused place order (lookahead 0, recency off).
   */
  private static final List<String> FUSED_PLACE_ORDER_12 =
      List.of(
          "r100", "r113", "r101", "r114", "r115", "r116", "r102", "r117", "r103", "r118", "r119",
          "r104");

  @AfterEach
  void clearProperty() {
    System.clearProperty(MemoryStore.RECENCY_LOOKAHEAD_PROPERTY);
  }

  private static MemoryStore seeded(RetrievalSettings settings) {
    var store =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(4),
            new Bm25TextIndex(),
            settings);
    var ages = new java.util.Random(844);
    for (var i = 0; i < 200; i++) {
      var id = "r" + (100 + i);
      var cos = 1.0 - 0.002 * i;
      var sin = Math.sqrt(1 - cos * cos);
      var axis = 1 + Math.floorMod(id.hashCode(), 3);
      var vector = new float[] {(float) cos, 0, 0, 0};
      vector[axis] = (float) sin;
      store.remember(
          MemoryRecord.create(
              id,
              SCOPE,
              MemoryType.SEMANTIC,
              "key " + id + " " + "filler ".repeat(Math.floorMod(i - SHIFT, 200)),
              Map.of(),
              NOW.minus(Duration.ofDays(ages.nextInt(60)))),
          vector);
    }
    return store;
  }

  private static List<String> recall(MemoryStore store, int k) {
    return store.recall(SCOPE, "key", QUERY, k, MemoryFilter.any(), NOW, false).stream()
        .map(MemoryRecord::id)
        .toList();
  }

  private static List<String> recallWith(String lookahead, RetrievalSettings settings, int k) {
    if (lookahead == null) {
      System.clearProperty(MemoryStore.RECENCY_LOOKAHEAD_PROPERTY);
    } else {
      System.setProperty(MemoryStore.RECENCY_LOOKAHEAD_PROPERTY, lookahead);
    }
    try (var store = seeded(settings)) {
      return recall(store, k);
    }
  }

  @Test
  void hybridWithRecencyOffEqualsTheMeasuredBehaviour() {
    assertThat(recallWith(null, RetrievalSettings.defaults().withoutRecency(), 12))
        .isEqualTo(HYBRID_OFF_12);
  }

  @Test
  void hybridWithRecencyOnEqualsTheMeasuredBehaviour() {
    assertThat(recallWith(null, RetrievalSettings.defaults().withRecency(0.8), 12))
        .isEqualTo(HYBRID_ON_12);
  }

  /**
   * The switch (#844): a window of 0 leaves plain fused place order, which is the order the fixture
   * gave before the change with the lookahead at 0, and which the default re-rank changes.
   */
  @Test
  void aWindowOfZeroLeavesPlainFusedPlaceOrder() {
    var off =
        recallWith(
            null, RetrievalSettings.defaults().withoutRecency().withFusedRerankWindow(0), 12);
    assertThat(off).isEqualTo(FUSED_PLACE_ORDER_12);
    assertThat(off).isNotEqualTo(HYBRID_OFF_12);
    assertThat(recallWith(null, RetrievalSettings.defaults().withoutRecency(), 12))
        .isEqualTo(HYBRID_OFF_12);
  }

  /**
   * Each retriever fetches for the re-rank's window, not the recency lookahead's, when no blend
   * applies: at a non-default bench lookahead the depth still follows the window.
   */
  @Test
  void withNoBlendTheFetchDepthFollowsTheRerankWindowNotTheLookahead() {
    var off = RetrievalSettings.defaults().withoutRecency();
    assertThat(hybridDepth("27", off)).isEqualTo((2 + 9) * 4);
    assertThat(hybridDepth("0", off)).isEqualTo((2 + 9) * 4);
    assertThat(hybridDepth("27", off.withFusedRerankWindow(3))).isEqualTo((2 + 3) * 4);
    assertThat(hybridDepth("27", off.withFusedRerankWindow(0))).isEqualTo(2 * 4);
    // With a blend the lookahead bounds placement and depth, as before.
    assertThat(hybridDepth("27", RetrievalSettings.defaults().withRecency(0.8)))
        .isEqualTo((2 + 27) * 4);
  }

  /**
   * A non-default window changes the order at a non-default bench lookahead too: the window, not
   * the lookahead, decides.
   */
  @Test
  void theWindowNotTheLookaheadDecidesTheOrder() {
    var off = RetrievalSettings.defaults().withoutRecency();
    assertThat(recallWith("27", off.withFusedRerankWindow(0), 12)).isEqualTo(FUSED_PLACE_ORDER_12);
    assertThat(recallWith("0", off, 12)).isEqualTo(HYBRID_OFF_12);
  }

  @Test
  void theWindowIsDescribedWhenItLeavesTheDefaultAndRefusedWhenNegative() {
    assertThat(RetrievalSettings.defaults().fusedRerankWindow()).isEqualTo(9);
    assertThat(RetrievalSettings.defaults().describe()).doesNotContain("fusedRerank");
    assertThat(RetrievalSettings.defaults().withFusedRerankWindow(0).describe())
        .endsWith(" fusedRerank=0");
    org.assertj.core.api.Assertions.assertThatThrownBy(
            () -> RetrievalSettings.defaults().withFusedRerankWindow(-1))
        .isInstanceOf(IllegalArgumentException.class);
  }

  /** The deepest semantic search one hybrid recall of two makes under {@code lookahead}. */
  private static int hybridDepth(String lookahead, RetrievalSettings settings) {
    if (lookahead == null) {
      System.clearProperty(MemoryStore.RECENCY_LOOKAHEAD_PROPERTY);
    } else {
      System.setProperty(MemoryStore.RECENCY_LOOKAHEAD_PROPERTY, lookahead);
    }
    var index = new DepthRecording(new BruteForceVectorIndex(4));
    try (var store =
        new MemoryStore(new InMemoryDocumentStore(), index, new Bm25TextIndex(), settings)) {
      for (var i = 0; i < 200; i++) {
        var id = "r" + (100 + i);
        var cos = 1.0 - 0.002 * i;
        var sin = Math.sqrt(1 - cos * cos);
        var vector = new float[] {(float) cos, 0, 0, 0};
        vector[1 + Math.floorMod(id.hashCode(), 3)] = (float) sin;
        store.remember(
            MemoryRecord.create(
                id,
                SCOPE,
                MemoryType.SEMANTIC,
                "key " + id,
                Map.of(),
                NOW.minus(Duration.ofDays(1))),
            vector);
      }
      index.deepest = 0;
      assertThat(recall(store, 2)).hasSize(2);
      return index.deepest;
    }
  }

  /** A vector index that records the deepest search asked of it. */
  private static final class DepthRecording
      implements com.integrallis.memory.api.store.VectorIndex {
    private final com.integrallis.memory.api.store.VectorIndex inner;
    int deepest;

    DepthRecording(com.integrallis.memory.api.store.VectorIndex inner) {
      this.inner = inner;
    }

    @Override
    public int dimension() {
      return inner.dimension();
    }

    @Override
    public void upsert(MemoryRecord record, float[] vector) {
      inner.upsert(record, vector);
    }

    @Override
    public boolean upsertRecord(MemoryRecord record) {
      return inner.upsertRecord(record);
    }

    @Override
    public boolean delete(MemoryScope segment, String id) {
      return inner.delete(segment, id);
    }

    @Override
    public boolean contains(MemoryScope segment, String id) {
      return inner.contains(segment, id);
    }

    @Override
    public java.util.Optional<float[]> vectorOf(MemoryScope segment, String id) {
      return inner.vectorOf(segment, id);
    }

    @Override
    public boolean needsRefresh(MemoryRecord record) {
      return inner.needsRefresh(record);
    }

    @Override
    public boolean needsReembedding(MemoryRecord record) {
      return inner.needsReembedding(record);
    }

    @Override
    public int size() {
      return inner.size();
    }

    @Override
    public List<com.integrallis.memory.api.query.ScoredId> search(
        float[] query, int k, MemoryFilter filter) {
      deepest = Math.max(deepest, k);
      return inner.search(query, k, filter);
    }

    @Override
    public com.integrallis.memory.api.store.CommitResult commit() {
      return inner.commit();
    }

    @Override
    public void clear() {
      inner.clear();
    }

    @Override
    public void compact() {
      inner.compact();
    }

    @Override
    public void close() {
      inner.close();
    }
  }

  /**
   * The re-rank does not depend on the recency lookahead (#844): with recency off the lookahead has
   * nothing to bound, so every lookahead returns the same order.
   */
  @Test
  void withRecencyOffTheLookaheadChangesNothing() {
    var off = RetrievalSettings.defaults().withoutRecency();
    for (var lookahead : List.of("0", "3", "27")) {
      assertThat(recallWith(lookahead, off, 12))
          .as("lookahead %s", lookahead)
          .isEqualTo(HYBRID_OFF_12);
    }
  }

  /** One order whatever k asks for, as #719 requires. */
  @Test
  void theRerankedOrderIsAPrefixAtEveryK() {
    try (var store = seeded(RetrievalSettings.defaults().withoutRecency())) {
      var deepest = recall(store, 24);
      assertThat(deepest.subList(0, 12)).isEqualTo(HYBRID_OFF_12);
      for (var k = 1; k < 24; k++) {
        assertThat(recall(store, k)).as("k=%d", k).isEqualTo(deepest.subList(0, k));
      }
    }
  }
}
