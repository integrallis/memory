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
package com.integrallis.memory.security;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.api.query.ScoredId;
import com.integrallis.memory.api.security.AgentGrant;
import com.integrallis.memory.api.security.IsolationPolicy;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.security.Sensitivity;
import com.integrallis.memory.api.store.CommitResult;
import com.integrallis.memory.api.store.VectorIndex;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import com.integrallis.memory.store.vectors.VectorCollectionIndex;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntFunction;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * #478: each retriever fetches {@code k × overFetch} candidates, so when more records the caller
 * may not read than that rank above every readable one, recall returned fewer than {@code k} (or
 * none) although readable matches existed. The acceptance shape from the issue: 100 private records
 * of another agent rank above 3 of the caller's own, and a recall at {@code k = 2} returns exactly
 * 2 of the caller's. Run on the exact scan and on the vectors index, semantic-only and hybrid (BM25
 * beside the embedding), and with records held for clearance in place of private ones.
 */
class RecallFillsKBehindUnreadableTest {

  static final MemoryScope TEAM = MemoryScope.of("acme", "team");
  static final Principal CODER = Principal.agent("coder", "acme", "team");
  static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  static final Instant T1 = Instant.parse("2026-04-01T00:00:00Z");
  static final int DIMENSION = 4;

  static Stream<Arguments> routes() {
    IntFunction<VectorIndex> brute = BruteForceVectorIndex::new;
    IntFunction<VectorIndex> vectors = VectorCollectionIndex::inMemory;
    return Stream.of(
        Arguments.of("brute", brute, false),
        Arguments.of("brute", brute, true),
        Arguments.of("vectors", vectors, false),
        Arguments.of("vectors", vectors, true));
  }

  private static MemoryStore engine(IntFunction<VectorIndex> index, boolean hybrid) {
    var settings = RetrievalSettings.defaults().withoutRecency();
    return new MemoryStore(
        new InMemoryDocumentStore(),
        index.apply(DIMENSION),
        hybrid ? new Bm25TextIndex() : null,
        hybrid ? settings : settings.semanticOnly());
  }

  /** Cosine to the query (axis 3); the other axes keep the vectors apart. */
  private static float[] at(double cosine, int axis) {
    var v = new float[DIMENSION];
    v[3] = (float) cosine;
    v[axis] = (float) Math.sqrt(1 - cosine * cosine);
    return v;
  }

  private static void put(MemoryStore engine, MemoryRecord record, float[] v) {
    engine.remember(record, v);
  }

  private static MemoryRecord note(String agent, String id, String text) {
    return MemoryRecord.create(
        id, TEAM.withAgent(agent), MemoryType.SEMANTIC, text, Map.of("authority", "AGENT"), T0);
  }

  private static List<String> recall(SecuredMemoryStore store, int k) {
    return store
        .recall(
            CODER,
            TEAM.withAgent("coder"),
            "deploy key vault",
            new float[] {0, 0, 0, 1},
            k,
            MemoryFilter.any(),
            T1,
            false)
        .stream()
        .map(MemoryRecord::id)
        .toList();
  }

  @ParameterizedTest(name = "{0} hybrid={2}")
  @MethodSource("routes")
  void aHundredPrivateRecordsAboveThreeReadableStillLeaveKReadable(
      String name, IntFunction<VectorIndex> index, boolean hybrid) {
    try (var engine = engine(index, hybrid)) {
      for (var i = 0; i < 100; i++) {
        put(
            engine,
            note("planner", "p" + i, "deploy key vault deploy key vault " + i),
            at(0.99 - i * 0.001, i % 3));
      }
      put(engine, note("coder", "a", "the coder wrote about the deploy schedule"), at(0.5, 0));
      put(engine, note("coder", "b", "the coder wrote about the key rotation"), at(0.45, 1));
      put(engine, note("coder", "c", "the coder wrote about the vault door"), at(0.4, 2));
      var store = SecuredMemoryStore.withDefaults(engine);
      store.isolation(new IsolationPolicy(false, false, true, List.of()));

      assertThat(recall(store, 2)).containsExactly("a", "b");
      assertThat(recall(store, 3)).containsExactly("a", "b", "c");
    }
  }

  @ParameterizedTest(name = "{0} hybrid={2}")
  @MethodSource("routes")
  void aHundredRecordsHeldForClearanceAboveThreeReadableStillLeaveKReadable(
      String name, IntFunction<VectorIndex> index, boolean hybrid) {
    try (var engine = engine(index, hybrid)) {
      for (var i = 0; i < 100; i++) {
        var held =
            MemoryRecord.create(
                    "h" + i,
                    TEAM,
                    MemoryType.SEMANTIC,
                    "deploy key vault deploy key vault " + i,
                    Map.of("authority", "HUMAN"),
                    T0)
                .withAccess(
                    com.integrallis.memory.api.security.AccessPolicy.defaults()
                        .withSensitivity(Sensitivity.CONFIDENTIAL));
        put(engine, held, at(0.99 - i * 0.001, i % 3));
      }
      put(engine, note("coder", "a", "the coder wrote about the deploy schedule"), at(0.5, 0));
      put(engine, note("coder", "b", "the coder wrote about the key rotation"), at(0.45, 1));
      put(engine, note("coder", "c", "the coder wrote about the vault door"), at(0.4, 2));
      var store = SecuredMemoryStore.withDefaults(engine);

      assertThat(recall(store, 2)).containsExactly("a", "b");
      assertThat(store.recallWithheldByClearance()).isPositive();
    }
  }

  /** Review of #487: pending records took places in the window although the loop skipped them. */
  @ParameterizedTest(name = "{0} hybrid={2}")
  @MethodSource("routes")
  void aHundredPendingRecordsAboveThreeReadableStillLeaveKReadable(
      String name, IntFunction<VectorIndex> index, boolean hybrid) {
    try (var engine = engine(index, hybrid)) {
      for (var i = 0; i < 100; i++) {
        put(
            engine,
            MemoryRecord.create(
                "q" + i,
                TEAM.withAgent("coder"),
                MemoryType.SEMANTIC,
                "deploy key vault deploy key vault " + i,
                Map.of("authority", "AGENT", MemoryStore.REVIEW_KEY, "pending"),
                T0),
            at(0.99 - i * 0.001, i % 3));
      }
      put(engine, note("coder", "a", "the coder wrote about the deploy schedule"), at(0.5, 0));
      put(engine, note("coder", "b", "the coder wrote about the key rotation"), at(0.45, 1));
      put(engine, note("coder", "c", "the coder wrote about the vault door"), at(0.4, 2));
      var store = SecuredMemoryStore.withDefaults(engine);
      store.isolation(new IsolationPolicy(false, false, true, List.of()));

      assertThat(recall(store, 2)).containsExactly("a", "b");
    }
  }

  /** Review of #487: records over a grant's cap counted as servable, then admit refused them. */
  @ParameterizedTest(name = "{0} hybrid={2}")
  @MethodSource("routes")
  void recordsOverAGrantsCapDoNotCountTowardK(
      String name, IntFunction<VectorIndex> index, boolean hybrid) {
    try (var engine = engine(index, hybrid)) {
      for (var i = 0; i < 100; i++) {
        put(
            engine,
            note("planner", "p" + i, "deploy key vault deploy key vault " + i),
            at(0.99 - i * 0.001, i % 3));
      }
      put(engine, note("coder", "a", "the coder wrote about the deploy schedule"), at(0.5, 0));
      put(engine, note("coder", "b", "the coder wrote about the key rotation"), at(0.45, 1));
      put(engine, note("coder", "c", "the coder wrote about the vault door"), at(0.4, 2));
      var store = SecuredMemoryStore.withDefaults(engine);
      store.isolation(
          new IsolationPolicy(false, false, true, List.of(new AgentGrant("coder", "planner", 1))));

      assertThat(recall(store, 3)).containsExactly("p0", "a", "b");
    }
  }

  /** Counts the searches a recall makes, so the deepening's cost can be bounded. */
  static final class Counting implements VectorIndex {
    final VectorIndex inner;
    final AtomicInteger searches = new AtomicInteger();
    int deepest;

    Counting(VectorIndex inner) {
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
    public boolean delete(com.integrallis.memory.api.model.MemoryScope segment, String id) {
      return inner.delete(segment, id);
    }

    @Override
    public boolean contains(com.integrallis.memory.api.model.MemoryScope segment, String id) {
      return inner.contains(segment, id);
    }

    @Override
    public Optional<float[]> vectorOf(
        com.integrallis.memory.api.model.MemoryScope segment, String id) {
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
    public List<ScoredId> search(float[] query, int k, MemoryFilter filter) {
      searches.incrementAndGet();
      deepest = Math.max(deepest, k);
      return inner.search(query, k, filter);
    }

    @Override
    public CommitResult commit() {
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
   * Review of #487: the deepening had no cap, so its cost grew with other agents' data. Another
   * agent's private records are excluded inside the index (the owner travels as a filter), so a
   * caller with fewer than k readable records of its own costs two searches, not one per doubling.
   */
  @ParameterizedTest(name = "{0}")
  @MethodSource("indexes")
  void aCallerWithFewerThanKReadableRecordsCostsABoundedNumberOfSearches(
      String name, IntFunction<VectorIndex> index) {
    var counting = new Counting(index.apply(DIMENSION));
    try (var engine =
        new MemoryStore(
            new InMemoryDocumentStore(),
            counting,
            null,
            RetrievalSettings.defaults().withoutRecency().semanticOnly())) {
      for (var i = 0; i < 2000; i++) {
        put(engine, note("planner", "p" + i, "private " + i), at(0.99 - i * 0.0001, i % 3));
      }
      put(engine, note("coder", "a", "the coder wrote about the deploy schedule"), at(0.5, 0));
      var store = SecuredMemoryStore.withDefaults(engine);
      store.isolation(new IsolationPolicy(false, false, true, List.of()));
      counting.searches.set(0);

      assertThat(recall(store, 2)).containsExactly("a");
      assertThat(counting.searches.get()).as("searches").isLessThanOrEqualTo(2);
      // The first window is k x overFetch, or k plus recall's lookahead when that is deeper
      // (#699): 11 here, still one search when it is filled and at most two in all.
      assertThat(counting.deepest)
          .as("deepest search")
          .isLessThanOrEqualTo(Math.max(2 * 4, 2 + MemoryStore.RECENCY_LOOKAHEAD));
    }
  }

  /**
   * Review of #487: what cannot travel as a filter (here, records held for clearance) is fetched
   * deeper only up to the cap, a multiple of the first window; a recall that hits it returns what
   * it found and is counted.
   */
  @ParameterizedTest(name = "{0}")
  @MethodSource("indexes")
  void deepeningStopsAtTheCapAndIsCounted(String name, IntFunction<VectorIndex> index) {
    var counting = new Counting(index.apply(DIMENSION));
    try (var engine =
        new MemoryStore(
            new InMemoryDocumentStore(),
            counting,
            null,
            RetrievalSettings.defaults().withoutRecency().semanticOnly())) {
      for (var i = 0; i < 2000; i++) {
        var held =
            MemoryRecord.create(
                    "h" + i,
                    TEAM,
                    MemoryType.SEMANTIC,
                    "held " + i,
                    Map.of("authority", "HUMAN"),
                    T0)
                .withAccess(
                    com.integrallis.memory.api.security.AccessPolicy.defaults()
                        .withSensitivity(Sensitivity.CONFIDENTIAL));
        put(engine, held, at(0.99 - i * 0.0001, i % 3));
      }
      put(engine, note("coder", "a", "the coder wrote about the deploy schedule"), at(0.5, 0));
      var store = SecuredMemoryStore.withDefaults(engine);
      assertThat(engine.recallDeepening()).as("default cap").isEqualTo(16);
      counting.searches.set(0);

      assertThat(recall(store, 2)).isEmpty();
      assertThat(counting.deepest).as("deepest search").isEqualTo(2 * 4 * 16);
      assertThat(counting.searches.get()).as("searches 8..128").isEqualTo(5);
      assertThat(engine.recallDeepeningCapped()).isEqualTo(1);

      engine.recallDeepening(1);
      counting.searches.set(0);
      assertThat(recall(store, 2)).isEmpty();
      assertThat(counting.searches.get()).as("a cap of 1 never deepens").isEqualTo(1);
      assertThat(engine.recallDeepeningCapped()).isEqualTo(2);
    }
  }

  static Stream<Arguments> indexes() {
    IntFunction<VectorIndex> brute = BruteForceVectorIndex::new;
    IntFunction<VectorIndex> vectors = VectorCollectionIndex::inMemory;
    return Stream.of(Arguments.of("brute", brute), Arguments.of("vectors", vectors));
  }
}
