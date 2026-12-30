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
package com.integrallis.memory.core.graph;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import org.junit.jupiter.api.Test;

class IndexedClaimGraphTest {
  private static final MemoryScope SCOPE = MemoryScope.of("acme", "team");
  private static final Instant THEN = Instant.parse("2026-01-01T00:00:00Z");
  private static final Instant NOW = THEN.plusSeconds(100);

  private static MemoryRecord claim(String id, String subject, String predicate, String object) {
    return MemoryRecord.create(
        id,
        SCOPE,
        MemoryType.SEMANTIC,
        id,
        Map.of("subject", subject, "predicate", predicate, "object", object),
        THEN);
  }

  private static MemoryStore store() {
    return new MemoryStore(
        new InMemoryDocumentStore(),
        new BruteForceVectorIndex(1),
        null,
        RetrievalSettings.defaults().semanticOnly());
  }

  private static void add(MemoryStore store, InMemoryClaimIndex index, MemoryRecord record) {
    store.remember(record, new float[] {1});
    index.index(record);
  }

  private static void equivalent(
      MemoryStore store,
      InMemoryClaimIndex index,
      String query,
      List<MemoryRecord> recalled,
      Instant now,
      Predicate<MemoryRecord> readable,
      int cap) {
    var full = ClaimGraph.assemble(store, SCOPE, now, readable);
    var expectedSeeds = new java.util.LinkedHashSet<>(full.seedsIn(query, 4));
    for (var record : recalled) {
      String subject = record.metadata().get("subject");
      if (subject != null && !subject.isBlank()) expectedSeeds.add(subject);
    }
    var actual = ClaimGraph.neighbourhood(store, index, SCOPE, query, recalled, now, cap, readable);
    assertThat(actual.seeds()).containsExactlyElementsOf(expectedSeeds);
    assertThat(actual.depth()).isEqualTo(full.depthFor(query, cap));
    for (String seed : expectedSeeds) {
      assertThat(actual.graph().walk(seed, actual.depth()))
          .containsExactlyElementsOf(full.walk(seed, actual.depth()));
    }
  }

  @Test
  void aScopedUnionMatchesFullAssemblyForWalkOrderAndFilteredBridges() {
    var team = MemoryScope.of("acme", "other-team");
    try (var store = store()) {
      var index = new InMemoryClaimIndex();
      add(store, index, claim("same", "alpha", "spouse", "bravo"));
      add(
          store,
          index,
          MemoryRecord.create(
              "same",
              team,
              MemoryType.SEMANTIC,
              "team claim",
              Map.of("subject", "bravo", "predicate", "lives-in", "object", "delta"),
              THEN));
      add(
          store,
          index,
          MemoryRecord.create(
              "loop",
              team,
              MemoryType.SEMANTIC,
              "cycle",
              Map.of("subject", "delta", "predicate", "knows", "object", "alpha"),
              THEN));
      for (var scopes : List.of(List.of(SCOPE, team), List.of(team, SCOPE))) {
        var all = scopes.stream().flatMap(scope -> store.records(scope).stream()).toList();
        for (boolean hideBridge : List.of(false, true)) {
          Predicate<MemoryRecord> readable =
              r -> !(hideBridge && r.scope().equals(team) && r.id().equals("same"));
          var full = ClaimGraph.assemble(store, all, NOW, readable);
          for (String query : List.of("alpha", "delta spouse lives-in knows", "unknown")) {
            for (int cap : List.of(1, 2, 3, 4)) {
              var actual =
                  ClaimGraph.neighbourhood(
                      store, index, scopes, query, List.of(), NOW, cap, readable);
              assertThat(actual.seeds()).containsExactlyElementsOf(full.seedsIn(query, 4));
              assertThat(actual.depth()).isEqualTo(full.depthFor(query, cap));
              for (String seed : actual.seeds())
                assertThat(actual.graph().walk(seed, actual.depth()))
                    .containsExactlyElementsOf(full.walk(seed, actual.depth()));
            }
          }
        }
      }
    }
  }

  @Test
  void preservesCyclesInverseEdgesSeedTiesAndDisconnectedPredicateDepth() {
    try (var store = store()) {
      var index = new InMemoryClaimIndex();
      add(store, index, claim("01", "alpha", "spouse", "bravo"));
      add(store, index, claim("02", "bravo", "lives-in", "delta"));
      add(store, index, claim("03", "delta", "knows", "alpha"));
      add(store, index, claim("04", "other", "disconnected", "elsewhere"));
      add(store, index, claim("05", "hidden-long-name", "private", "alpha"));
      for (int cap : List.of(1, 2, 3, 4)) {
        for (String query :
            List.of("alpha bravo lives-in disconnected", "delta knows", "unknown")) {
          equivalent(store, index, query, List.of(), NOW, r -> !r.id().equals("05"), cap);
          equivalent(
              store,
              index,
              query,
              List.of(store.get(SCOPE, "01").orElseThrow()),
              NOW,
              r -> !r.id().equals("05"),
              cap);
        }
      }
    }
  }

  @Test
  void privateAndFutureEdgesCannotSupplyASeedOrBridge() {
    try (var store = store()) {
      var index = new InMemoryClaimIndex();
      add(store, index, claim("01", "public", "connects", "private-node"));
      add(store, index, claim("02", "private-node", "connects", "secret"));
      add(
          store,
          index,
          MemoryRecord.create(
              "03",
              SCOPE,
              MemoryType.SEMANTIC,
              "future",
              Map.of("subject", "future-node", "predicate", "reveals", "object", "secret"),
              NOW.plusSeconds(10)));
      equivalent(
          store,
          index,
          "public future-node private-node",
          List.of(),
          NOW,
          r -> !r.id().equals("02"),
          3);
      var view =
          ClaimGraph.neighbourhood(
              store, index, SCOPE, "public", List.of(), NOW, 3, r -> !r.id().equals("02"));
      assertThat(view.graph().entities()).doesNotContain("secret", "future-node");
    }
  }

  @Test
  void denseHubPreservesTheFullScansOrderedDegreeLimit() {
    try (var store = store()) {
      var index = new InMemoryClaimIndex();
      for (int i = 99; i >= 0; i--) {
        String id = String.format(java.util.Locale.ROOT, "%03d", i);
        add(store, index, claim(id, "hub", "edge-" + i, "node-" + id));
      }
      equivalent(store, index, "hub", List.of(), NOW, r -> !r.id().endsWith("0"), 2);
    }
  }

  @Test
  void rewritesAndRemovalDropOldVocabularyWithoutCrossingSegments() {
    var index = new InMemoryClaimIndex();
    index.index(claim("same", "old", "old-predicate", "old-value"));
    var elsewhere = MemoryScope.of("other", "team");
    index.index(
        MemoryRecord.create(
            "same",
            elsewhere,
            MemoryType.SEMANTIC,
            "other",
            Map.of("subject", "old", "predicate", "old-predicate", "object", "old-value"),
            THEN));
    index.index(claim("same", "new", "new-predicate", "new-value"));
    assertThat(index.matching(SCOPE, "old old-predicate old-value")).isEmpty();
    assertThat(index.incident(SCOPE, "new")).containsExactly("same");
    index.remove(SCOPE, Set.of("same"));
    assertThat(index.matching(SCOPE, "new new-predicate new-value")).isEmpty();
    assertThat(index.incident(elsewhere, "old")).containsExactly("same");
    index.clear(elsewhere);
    assertThat(index.matching(elsewhere, "old old-predicate old-value")).isEmpty();
  }

  @Test
  void anInvalidatedEdgeRemainsAvailableOnlyAtItsHistoricalInstant() {
    try (var store = store()) {
      var index = new InMemoryClaimIndex();
      add(store, index, claim("01", "anchor", "connects", "bridge"));
      add(
          store,
          index,
          claim("02", "bridge", "connects", "retired").invalidate(THEN.plusSeconds(50)));
      equivalent(store, index, "anchor", List.of(), THEN.plusSeconds(25), r -> true, 3);
      equivalent(store, index, "anchor", List.of(), NOW, r -> true, 3);
      assertThat(
              ClaimGraph.neighbourhood(store, index, SCOPE, "anchor", List.of(), NOW, 3, r -> true)
                  .graph()
                  .entities())
          .doesNotContain("retired");
    }
  }
}
