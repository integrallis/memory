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

import com.integrallis.memory.api.admission.AdmissionJournal;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.api.security.AgentGrant;
import com.integrallis.memory.api.security.IsolationPolicy;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Agent isolation in a secured recall, after unreadable records are skipped before the cut to k (PR
 * #451 re-review): the ACCESS_DENIED line means "withheld from your result", counting another
 * agent's records that ranked within the first k positions of the fused order and so would have
 * been served had the caller been allowed to read them; and a granted owner's records over the
 * grant's cap neither take a result slot nor are access-touched.
 */
class SecuredRecallIsolationAccountingTest {

  static final MemoryScope TEAM = MemoryScope.of("acme", "team");
  static final Principal CODER = Principal.agent("coder", "acme", "team");
  static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  static final Instant T1 = Instant.parse("2026-04-01T00:00:00Z");

  final List<AdmissionJournal.Entry> lines = new ArrayList<>();

  private MemoryStore engine() {
    var engine =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(4),
            null,
            RetrievalSettings.defaults().semanticOnly().withoutRecency());
    engine.admissionJournal(AdmissionJournal.inMemory(lines));
    return engine;
  }

  /** Cosines to the query (axis 3): the score fixes the rank, the other axes keep them apart. */
  private static float[] at(double cosine, int axis) {
    var v = new float[4];
    v[3] = (float) cosine;
    v[axis] = (float) Math.sqrt(1 - cosine * cosine);
    return v;
  }

  private static void put(MemoryStore engine, String agent, String id, float[] v) {
    engine.remember(
        MemoryRecord.create(
            id,
            TEAM.withAgent(agent),
            MemoryType.SEMANTIC,
            "note " + id,
            Map.of("authority", "AGENT"),
            T0),
        v);
  }

  private List<String> recall(SecuredMemoryStore store, int k, boolean touch) {
    lines.clear();
    return store
        .recall(
            CODER,
            TEAM.withAgent("coder"),
            "query",
            new float[] {0, 0, 0, 1},
            k,
            MemoryFilter.any(),
            T1,
            touch)
        .stream()
        .map(MemoryRecord::id)
        .toList();
  }

  private List<String> denied() {
    return lines.stream()
        .filter(l -> l.outcome() == AdmissionJournal.Outcome.ACCESS_DENIED)
        .map(AdmissionJournal.Entry::detail)
        .toList();
  }

  @Test
  void kOfOneBehindThreePrivateRecordsWithholdsOne() {
    try (var engine = engine()) {
      put(engine, "planner", "p1", at(0.99, 0));
      put(engine, "planner", "p2", at(0.98, 1));
      put(engine, "planner", "p3", at(0.97, 2));
      put(engine, "coder", "a", at(0.5, 0));
      var store = SecuredMemoryStore.withDefaults(engine);
      store.isolation(new IsolationPolicy(false, false, true, List.of()));

      assertThat(recall(store, 1, false)).containsExactly("a");
      // Only p1 held the one result position; p2 and p3 were never going to be served.
      assertThat(denied()).containsExactly("agent coder withheld 1 of planner (no grant)");
    }
  }

  @Test
  void aLargerKWithholdsTheUnreadableRecordsWithinTheFirstKPositions() {
    try (var engine = engine()) {
      // Fused order: p1, a, p2, b, p3, c. The first three positions hold p1, a, p2.
      put(engine, "planner", "p1", at(0.99, 0));
      put(engine, "coder", "a", at(0.95, 1));
      put(engine, "planner", "p2", at(0.9, 2));
      put(engine, "coder", "b", at(0.85, 0));
      put(engine, "planner", "p3", at(0.8, 1));
      put(engine, "coder", "c", at(0.75, 2));
      var store = SecuredMemoryStore.withDefaults(engine);
      store.isolation(new IsolationPolicy(false, false, true, List.of()));

      assertThat(recall(store, 3, false)).containsExactly("a", "b", "c");
      assertThat(denied()).containsExactly("agent coder withheld 2 of planner (no grant)");
    }
  }

  @Test
  void recordsOverAGrantsCapTakeNoSlotAndAreNotTouched() {
    try (var engine = engine()) {
      put(engine, "planner", "p1", at(0.99, 0));
      put(engine, "planner", "p2", at(0.98, 1));
      put(engine, "planner", "p3", at(0.97, 2));
      put(engine, "coder", "a", at(0.6, 0));
      put(engine, "coder", "b", at(0.5, 1));
      var store = SecuredMemoryStore.withDefaults(engine);
      store.isolation(
          new IsolationPolicy(false, false, true, List.of(new AgentGrant("coder", "planner", 1))));

      // One planner record through the grant, then the coder's own: two results for k=2.
      assertThat(recall(store, 2, true)).containsExactly("p1", "a");
      var p2 = engine.get(TEAM.withAgent("planner"), "p2").orElseThrow();
      var p3 = engine.get(TEAM.withAgent("planner"), "p3").orElseThrow();
      assertThat(p2.accessCount()).as("p2 is over the cap: not touched").isZero();
      assertThat(p3.accessCount()).as("p3 is over the cap: not touched").isZero();
      assertThat(engine.get(TEAM.withAgent("planner"), "p1").orElseThrow().accessCount())
          .isEqualTo(1);
    }
  }

  /**
   * Review of #719: recall reads a lookahead of hits below its k places, and the grant's cap
   * refuses some of them. A refusal is withheld from the caller only when it would have taken one
   * of the k places had the cap allowed it, so only then is it journalled as withheld.
   */
  @Test
  void aRecordOverTheCapIsWithheldOnlyWhenItWouldHaveTakenAPlace() {
    try (var engine = engine()) {
      put(engine, "planner", "p1", at(0.99, 0));
      put(engine, "coder", "a", at(0.95, 1));
      put(engine, "coder", "b", at(0.94, 2));
      put(engine, "coder", "c", at(0.93, 0));
      // Over the cap and fifth by score: inside the lookahead of k=2, outside its two places.
      put(engine, "planner", "p2", at(0.92, 1));
      var store = SecuredMemoryStore.withDefaults(engine);
      store.isolation(
          new IsolationPolicy(false, false, true, List.of(new AgentGrant("coder", "planner", 1))));

      assertThat(recall(store, 2, false)).containsExactly("p1", "a");
      assertThat(denied()).as("p2 would not have been placed").isEmpty();

      // At k=5 p2 would have taken the fifth place: it is withheld.
      assertThat(recall(store, 5, false)).containsExactly("p1", "a", "b", "c");
      assertThat(denied()).hasSize(1);
      assertThat(denied().getFirst()).contains("withheld 1 of planner");
    }
  }
}
