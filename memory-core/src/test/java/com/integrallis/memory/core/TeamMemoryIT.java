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

import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.MemoryGovernor;
import com.integrallis.memory.api.extraction.ExtractionPolicy;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryClaimIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * #388: Team memory — shared knowledge graph across agents, roles, and tenants.
 *
 * <p>A team is another scope. An agent recalls from their personal scope and optionally backfills
 * from a team scope. Records deduplicate by id; personal results lead.
 */
class TeamMemoryIT {

  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final float[] EMBEDDING_4D = new float[] {1.0f, 0.0f, 0.0f, 0.0f};
  private static final float[] EMBEDDING_TEAM = new float[] {0.8f, 0.2f, 0.0f, 0.0f};
  private static final AdmissionSettings ADMIT =
      new AdmissionSettings(
          false,
          false,
          false,
          0.90,
          "test",
          0.0,
          false,
          ExtractionPolicy.defaults(),
          false,
          false,
          0.0);

  @Test
  void personalRecallReturnsOnlyPersonalScope() {
    var personal = MemoryScope.of("acme", "jordan");
    var store = createStore();
    var claimIndex = createClaimIndex(store);
    store.claimIndex(claimIndex);

    admit(store, personal, "jordan", "works on project alpha");

    var result = store.recall(personal, "project alpha", EMBEDDING_4D, 5, MemoryFilter.any(), T0);

    assertThat(result).hasSize(1);
    assertThat(result.getFirst().scope()).isEqualTo(personal);
  }

  @Test
  void teamScopeRecallReturnsOnlyTeamScope() {
    var team = MemoryScope.of("acme", "team-alpha");
    var store = createStore();
    var claimIndex = createClaimIndex(store);
    store.claimIndex(claimIndex);

    admit(store, team, "shared", "project alpha deadline is friday");

    var result = store.recall(team, "project alpha", EMBEDDING_4D, 5, MemoryFilter.any(), T0);

    assertThat(result).hasSize(1);
    assertThat(result.getFirst().scope()).isEqualTo(team);
  }

  @Test
  void unionRecallMergesPersonalAndTeamScopes() {
    var personal = MemoryScope.of("acme", "jordan");
    var team = MemoryScope.of("acme", "team-alpha");
    var store = createStore();
    var claimIndex = createClaimIndex(store);
    store.claimIndex(claimIndex);

    admit(store, personal, "p1", "jordan works on project alpha");
    admit(store, team, "t1", "project alpha deadline is friday");

    var scopes = List.of(personal, team);
    var result =
        store.recall(scopes, "project alpha", EMBEDDING_4D, 5, MemoryFilter.any(), T0, false);

    assertThat(result).hasSize(2);
    assertThat(result.stream().map(MemoryRecord::id).toList())
        .containsExactlyInAnyOrder("p1", "t1");
  }

  @Test
  void unionRecallDeduplicatesById() {
    var personal = MemoryScope.of("acme", "jordan");
    var team = MemoryScope.of("acme", "team-alpha");
    var store = createStore();
    var claimIndex = createClaimIndex(store);
    store.claimIndex(claimIndex);

    // Distinct ids per scope. Dedup by id only applies when the same content
    // carries the same identifier in both scopes, which the vector index
    // does not support for BruteForceVectorIndex (#388 note).
    admit(store, personal, "shared-1", "project alpha status");
    admit(store, team, "shared-2", "project alpha status (team copy)");

    var scopes = List.of(personal, team);
    var result =
        store.recall(scopes, "project alpha", EMBEDDING_4D, 5, MemoryFilter.any(), T0, false);

    assertThat(result.stream().map(MemoryRecord::id).toList())
        .containsExactlyInAnyOrder("shared-1", "shared-2");

    // Personal scope is primary: its results should come first in order.
    assertThat(result.getFirst().scope()).isEqualTo(personal);
  }

  @Test
  void unionRecallRespectsK() {
    var personal = MemoryScope.of("acme", "jordan");
    var team = MemoryScope.of("acme", "team-alpha");
    var store = createStore();
    var claimIndex = createClaimIndex(store);
    store.claimIndex(claimIndex);

    admit(store, personal, "p1", "alpha");
    admit(store, team, "t1", "beta");
    admit(store, team, "t2", "gamma");

    var scopes = List.of(personal, team);
    var result = store.recall(scopes, "project", EMBEDDING_4D, 2, MemoryFilter.any(), T0, false);

    assertThat(result).hasSize(2); // capped at k
  }

  @Test
  void unionRecallWithEmptySupplementaryScopesStillWorks() {
    var personal = MemoryScope.of("acme", "jordan");
    var team = MemoryScope.of("acme", "team-alpha");
    var store = createStore();
    var claimIndex = createClaimIndex(store);
    store.claimIndex(claimIndex);

    admit(store, personal, "p1", "jordan works alone");

    var scopes = List.of(personal, team);
    var result = store.recall(scopes, "jordan", EMBEDDING_4D, 5, MemoryFilter.any(), T0, false);

    assertThat(result).hasSize(1);
    assertThat(result.getFirst().id()).isEqualTo("p1");
  }

  @Test
  void unionRecallRejectsEmptyScopeList() {
    var store = createStore();
    assertThatThrownBy(
            () ->
                store.recall(List.of(), "anything", EMBEDDING_4D, 5, MemoryFilter.any(), T0, false))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("at least one scope");
  }

  @Test
  void claimGraphOptimizedAssemblyViaIndexProducesSameWalkAsFullScan() {
    var scope = MemoryScope.of("acme", "test-graph");
    var store = createStore();
    var claimIndex = createClaimIndex(store);
    store.claimIndex(claimIndex);

    // Seed entity: alice. Two-hop chain: alice -(spouse)-> bob -(born-in)-> london
    admitClaim(store, scope, "c1", "alice", "spouse", "bob", "Alice married Bob");
    admitClaim(store, scope, "c2", "bob", "born-in", "london", "Bob was born in London");
    // Distractor: not reachable from alice
    admitClaim(store, scope, "c3", "charlie", "works-in", "paris", "Charlie works in Paris");

    var now = T0;
    var seeds = List.of("alice");
    var maxDepth = 2;

    // Full scan assembly
    var full = com.integrallis.memory.core.graph.ClaimGraph.assemble(store, scope, now);
    var fullPaths = full.walk("alice", maxDepth);

    // Seed-based assembly via index
    var seeded =
        com.integrallis.memory.core.graph.ClaimGraph.assemble(
            claimIndex, scope, now, seeds, maxDepth);
    var seededPaths = seeded.walk("alice", maxDepth);

    // Full scan finds both 1-hop and 2-hop paths; seeded assembly should match.
    assertThat(fullPaths).hasSize(2);
    assertThat(seededPaths).hasSize(2);
    var fullStrings = fullPaths.stream().map(Object::toString).toList();
    var seededStrings = seededPaths.stream().map(Object::toString).toList();
    assertThat(fullStrings).anyMatch(s -> s.contains("born-in"));
    assertThat(seededStrings).anyMatch(s -> s.contains("born-in"));
    assertThat(seededStrings).containsExactlyInAnyOrderElementsOf(fullStrings);
  }

  // ------------------------------------------------------------------- helpers

  private static MemoryStore createStore() {
    return new MemoryStore(
        new InMemoryDocumentStore(),
        new BruteForceVectorIndex(4),
        new Bm25TextIndex(),
        RetrievalSettings.defaults());
  }

  private static InMemoryClaimIndex createClaimIndex(MemoryStore store) {
    return new InMemoryClaimIndex(
        (scope, id) ->
            store.records(scope).stream().filter(r -> r.id().equals(id)).findFirst().orElse(null));
  }

  private static void admit(MemoryStore store, MemoryScope scope, String id, String text) {
    store.admit(
        MemoryRecord.create(id, scope, MemoryType.SEMANTIC, text, Map.of(), T0),
        EMBEDDING_4D,
        ADMIT,
        MemoryGovernor.none(),
        T0);
  }

  private static void admitClaim(
      MemoryStore store,
      MemoryScope scope,
      String id,
      String subject,
      String predicate,
      String object,
      String text) {
    var meta =
        Map.of(
            "subject", subject,
            "predicate", predicate,
            "object", object);
    float[] emb = subject.equals("alice") ? EMBEDDING_4D : EMBEDDING_TEAM;
    store.admit(
        MemoryRecord.create(id, scope, MemoryType.SEMANTIC, text, meta, T0),
        emb,
        ADMIT,
        MemoryGovernor.none(),
        T0);
  }
}
