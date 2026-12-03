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
import com.integrallis.memory.api.security.IsolationPolicy;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.security.Sensitivity;
import com.integrallis.memory.api.store.VectorIndex;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import com.integrallis.memory.store.vectors.VectorCollectionIndex;
import java.time.Instant;
import java.util.List;
import java.util.Map;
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
}
