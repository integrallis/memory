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
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * PR #451 re-review (head b25a253d). The served predicate keeps another agent's private memories
 * out of the window, the reranker and the gate, but two later and earlier stages still read them:
 * fusion ranks over the full candidate set before the predicate runs, and the claim walk
 * (expandAlongClaims) assembles the whole segment's claims and narrates them into a synthetic
 * record scoped to the caller's segment, which isolate() keeps (owner == null).
 */
class UnreadableRecordsStillShapeRecallTest {

  static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  static final Principal CODER = Principal.agent("coder", "acme", "jordan");
  static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  static final Instant T1 = Instant.parse("2026-04-01T00:00:00Z");

  static MemoryRecord owned(String agent, String id, String content, Map<String, String> meta) {
    var m = new java.util.HashMap<>(meta);
    m.put("authority", "AGENT");
    return MemoryRecord.create(id, JORDAN.withAgent(agent), MemoryType.SEMANTIC, content, m, T0);
  }

  private static List<String> coderOrder(boolean withPlannerNote) {
    var engine =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(3),
            new Bm25TextIndex(),
            RetrievalSettings.defaults().withoutRecency());
    try (engine) {
      var store = SecuredMemoryStore.withDefaults(engine);
      store.isolation(new IsolationPolicy(false, false, true, List.of()));
      // Semantic: [P 1.0, A 0.8]; C is orthogonal (not a semantic hit). Lexical "zebra": [C].
      if (withPlannerNote) {
        engine.remember(
            owned("planner", "P", "planner private note", Map.of()), new float[] {1, 0, 0});
      }
      engine.remember(
          owned("coder", "A", "coder note alpha", Map.of()), new float[] {0.8f, 0.6f, 0});
      engine.remember(owned("coder", "C", "zebra zebra", Map.of()), new float[] {0, 0, 1});
      return store
          .recall(CODER, JORDAN, "zebra", new float[] {1, 0, 0}, 2, MemoryFilter.any(), T1, false)
          .stream()
          .map(MemoryRecord::id)
          .toList();
    }
  }

  /**
   * RRF k=1. With P present: A = 1/3, C = 1/2, so [C, A]. Without P: A = 1/2, C = 1/2, id
   * tie-break, so [A, C]. The coder can read neither P nor anything about it, yet P decides its
   * order.
   */
  @Test
  void anotherAgentsPrivateMemoryDoesNotChangeTheOrderICanRead() {
    assertThat(coderOrder(true)).containsExactlyElementsOf(coderOrder(false));
  }

  /** graph-hops=1: the coder's own claim seeds a walk into the planner's private claim. */
  @Test
  void theClaimWalkDoesNotNarrateAnotherAgentsPrivateClaim() {
    var engine =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(3),
            null,
            RetrievalSettings.defaults().semanticOnly().withGraphHops(1));
    try (engine) {
      var store = SecuredMemoryStore.withDefaults(engine);
      store.isolation(new IsolationPolicy(false, false, true, List.of()));
      engine.remember(
          owned(
              "coder",
              "c1",
              "Ada founded Acme.",
              Map.of("subject", "Ada", "predicate", "founded", "object", "Acme")),
          new float[] {1, 0, 0});
      engine.remember(
          owned(
              "planner",
              "p1",
              "Acme is based in Leeds.",
              Map.of("subject", "Acme", "predicate", "based-in", "object", "Leeds")),
          new float[] {0, 1, 0});

      var served =
          store.recall(
              CODER,
              JORDAN,
              "Who founded Acme?",
              new float[] {1, 0, 0},
              1,
              MemoryFilter.any(),
              T1,
              false);

      assertThat(served).extracting(MemoryRecord::id).doesNotContain("p1");
      // Fails if the narration of the planner's private claim is served to the coder.
      assertThat(served).extracting(MemoryRecord::content).noneMatch(t -> t.contains("Leeds"));
    }
  }
}
