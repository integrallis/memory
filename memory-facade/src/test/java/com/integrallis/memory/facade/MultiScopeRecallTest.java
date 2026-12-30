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
package com.integrallis.memory.facade;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.MemoryGovernor;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.api.security.AccessPolicy;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.security.Sensitivity;
import com.integrallis.memory.core.MemoryStore;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class MultiScopeRecallTest {
  private static final MemoryScope A = MemoryScope.of("acme", "a");
  private static final MemoryScope B = MemoryScope.of("acme", "b");
  private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");
  private static final Instant T1 = Instant.parse("2026-02-01T00:00:00Z");
  private static final Instant NOW = Instant.parse("2026-03-01T00:00:00Z");
  private static final Embedder EMBEDDER =
      new Embedder() {
        public float[] embed(String text) {
          return new float[] {1, 0};
        }

        public int dimension() {
          return 2;
        }
      };

  private Memory memory() {
    return Memory.builder().embedder(EMBEDDER).clock(Clock.fixed(NOW, ZoneOffset.UTC)).build();
  }

  private LinkedHashMap<MemoryScope, Principal> callers(MemoryScope... scopes) {
    var callers = new LinkedHashMap<MemoryScope, Principal>();
    for (var scope : scopes)
      callers.put(scope, Principal.service("reader", scope.tenantId(), scope.scopeId()));
    return callers;
  }

  private MemoryRecord record(String id, MemoryScope scope, String text) {
    return MemoryRecord.create(id, scope, MemoryType.SEMANTIC, text, Map.of(), T0);
  }

  @Test
  void secureBackfillKeepsDistinctScopedIdsAndTouchesOnlyThePrimary() {
    try (var memory = memory()) {
      memory
          .engine()
          .remember(record("same-id", A, "The primary ledger cutover."), new float[] {1, 0});
      memory
          .engine()
          .remember(
              record("hidden", B, "A secret ledger cutover.")
                  .withAccess(AccessPolicy.defaults().withSensitivity(Sensitivity.RESTRICTED)),
              new float[] {1, 0});
      memory
          .engine()
          .remember(record("same-id", B, "The supplementary ledger cutover."), new float[] {1, 0});
      var found = memory.recall(callers(A, B), "ledger cutover", 2, MemoryFilter.any(), true);
      assertThat(found)
          .extracting(r -> r.scope().scopeId() + ":" + r.id())
          .containsExactly("a:same-id", "b:same-id");
      assertThat(memory.engine().get(A, "same-id").orElseThrow().accessCount()).isEqualTo(1);
      assertThat(memory.engine().get(B, "same-id").orElseThrow().accessCount()).isZero();
      assertThat(memory.engine().get(B, "hidden").orElseThrow().accessCount()).isZero();
    }
  }

  @Test
  void mixedTenantsAreRefusedBeforeAnyPrimaryTouch() {
    try (var memory = memory()) {
      var stored = record("first", A, "The primary ledger cutover.");
      memory.engine().remember(stored, new float[] {1, 0});
      var otherTenant = MemoryScope.of("globex", "b");
      assertThatThrownBy(
              () -> memory.recall(callers(A, otherTenant), "ledger", 1, MemoryFilter.any(), true))
          .isInstanceOf(IllegalArgumentException.class);
      assertThat(memory.engine().get(A, "first").orElseThrow()).isEqualTo(stored);
    }
  }

  @Test
  void currentVersionsRemainBesideTheirHistoricalResultsWithoutTakingRankedSlots() {
    try (var memory = memory()) {
      memory.engine().appendCurrentVersion(true);
      memory
          .engine()
          .remember(record("primary", A, "The primary ledger uses a weekend."), new float[] {1, 0});
      memory
          .engine()
          .remember(record("old", B, "The engineering ledger uses Thursday."), new float[] {1, 0});
      memory
          .engine()
          .supersede(
              B,
              "old",
              null,
              MemoryRecord.create(
                  "new",
                  B,
                  MemoryType.SEMANTIC,
                  "The engineering ledger uses Friday.",
                  Map.of(),
                  T1),
              new float[] {0, 1},
              AdmissionSettings.defaults(),
              MemoryGovernor.none(),
              T1,
              "b",
              MemoryStore.CandidateAccess.system("test"));
      var found =
          memory.recall(
              callers(A, B),
              "ledger",
              2,
              MemoryFilter.any().validAt(Instant.parse("2026-01-15T00:00:00Z")),
              false);
      assertThat(found).extracting(MemoryRecord::id).containsExactly("primary", "old", "new");
    }
  }

  @Test
  void oneWalkCrossesAuthorizedSegmentsWithoutCollapsingEqualIds() {
    try (var memory =
        Memory.builder()
            .embedder(EMBEDDER)
            .clock(Clock.fixed(NOW, ZoneOffset.UTC))
            .retrieval(RetrievalSettings.defaults().withGraphHops(3).withNarratedExpansion(false))
            .build()) {
      var first = claim("same", A, "alpha", "bravo");
      var second = claim("same", B, "bravo", "charlie");
      memory.engine().remember(first, new float[] {1, 0});
      memory.engine().remember(second, new float[] {0, 1});
      var foreign = MemoryScope.of("acme", "not-selected");
      memory.engine().remember(claim("private", foreign, "charlie", "secret"), new float[] {0, 1});

      var found = memory.recall(callers(A, B), "alpha", 1, MemoryFilter.any(), false);

      assertThat(found)
          .extracting(r -> r.scope().scopeId() + ":" + r.id())
          .containsExactly("a:same", "b:same");
      assertThat(found).extracting(MemoryRecord::content).doesNotContain("charlie connects secret");
      assertThat(memory.engine().get(A, "same").orElseThrow().accessCount()).isZero();
      assertThat(memory.engine().get(B, "same").orElseThrow().accessCount()).isZero();
    }
  }

  @Test
  void anUnreadableBridgeCannotIntroduceItsReadableDescendant() {
    try (var memory =
        Memory.builder()
            .embedder(EMBEDDER)
            .clock(Clock.fixed(NOW, ZoneOffset.UTC))
            .retrieval(RetrievalSettings.defaults().withGraphHops(3).withNarratedExpansion(false))
            .build()) {
      memory.engine().remember(claim("first", A, "alpha", "bravo"), new float[] {1, 0});
      memory
          .engine()
          .remember(
              claim("bridge", B, "bravo", "charlie")
                  .withMetadata("predicate", "traverses")
                  .withAccess(AccessPolicy.defaults().withSensitivity(Sensitivity.RESTRICTED)),
              new float[] {0, 1});
      memory.engine().remember(claim("leaf", B, "charlie", "delta"), new float[] {0, 1});

      assertThat(
              memory.recall(
                  callers(A, B), "alpha connects traverses", 1, MemoryFilter.any(), false))
          .extracting(MemoryRecord::id)
          .containsExactly("first");
      var cleared = callers(A, B);
      cleared.put(B, cleared.get(B).withClearance(Sensitivity.RESTRICTED));
      assertThat(memory.recall(cleared, "alpha connects traverses", 1, MemoryFilter.any(), false))
          .extracting(MemoryRecord::id)
          .containsExactly("first", "bridge", "leaf");
    }
  }

  @Test
  void repeatedBindingsForOnePartitionAreRefusedBeforeTouch() {
    try (var memory = memory()) {
      var stored = record("first", A, "Primary.");
      memory.engine().remember(stored, new float[] {1, 0});
      assertThatThrownBy(
              () ->
                  memory.recall(
                      callers(A, A.withAgent("other")), "primary", 1, MemoryFilter.any(), true))
          .isInstanceOf(IllegalArgumentException.class);
      assertThat(memory.engine().get(A, "first").orElseThrow()).isEqualTo(stored);
    }
  }

  private MemoryRecord claim(String id, MemoryScope scope, String from, String to) {
    return MemoryRecord.create(
        id,
        scope,
        MemoryType.SEMANTIC,
        from + " connects " + to,
        Map.of("subject", from, "predicate", "connects", "object", to),
        T0);
  }

  @Test
  void aNarrationNeverRelabelsEvidenceFromTwoSourceSegments() {
    var c = MemoryScope.of("acme", "c");
    try (var memory =
        Memory.builder()
            .embedder(EMBEDDER)
            .clock(Clock.fixed(NOW, ZoneOffset.UTC))
            .retrieval(RetrievalSettings.defaults().withGraphHops(2))
            .build()) {
      memory.engine().remember(record("base", A, "Primary context."), new float[] {1, 0});
      memory.engine().remember(claim("same", B, "alpha", "bravo"), new float[] {0, 1});
      memory.engine().remember(claim("same", c, "bravo", "charlie"), new float[] {0, 1});
      assertThat(memory.recall(callers(A, B, c), "alpha", 1, MemoryFilter.any(), false))
          .extracting(r -> r.scope().scopeId() + ":" + r.id())
          .containsExactly("a:base", "b:same", "c:same");
    }
  }

  @Test
  void graphEdgesRespectKnownAtInSupplementarySegments() {
    try (var memory =
        Memory.builder()
            .embedder(EMBEDDER)
            .clock(Clock.fixed(NOW, ZoneOffset.UTC))
            .retrieval(RetrievalSettings.defaults().withGraphHops(2).withNarratedExpansion(false))
            .build()) {
      memory.engine().remember(claim("first", A, "alpha", "bravo"), new float[] {1, 0});
      memory
          .engine()
          .remember(
              MemoryRecord.create(
                  "later",
                  B,
                  MemoryType.SEMANTIC,
                  "bravo connects charlie",
                  Map.of("subject", "bravo", "predicate", "connects", "object", "charlie"),
                  T1),
              new float[] {0, 1});
      assertThat(memory.recall(callers(A, B), "alpha", 1, MemoryFilter.any().knownAt(T0), false))
          .extracting(MemoryRecord::id)
          .containsExactly("first");
      assertThat(memory.recall(callers(A, B), "alpha", 1, MemoryFilter.any(), false))
          .extracting(MemoryRecord::id)
          .containsExactly("first", "later");
    }
  }

  @Test
  void crossSegmentWalksStillEnforceTheGrantedAgentsCap() {
    try (var memory =
        Memory.builder()
            .embedder(EMBEDDER)
            .clock(Clock.fixed(NOW, ZoneOffset.UTC))
            .retrieval(RetrievalSettings.defaults().withGraphHops(3).withNarratedExpansion(false))
            .build()) {
      memory
          .engine()
          .remember(claim("first", A.withAgent("reader"), "alpha", "bravo"), new float[] {1, 0});
      memory
          .engine()
          .remember(
              claim("bridge", B.withAgent("planner"), "bravo", "charlie")
                  .withMetadata("predicate", "traverses"),
              new float[] {0, 1});
      memory
          .engine()
          .remember(claim("leaf", B.withAgent("planner"), "charlie", "delta"), new float[] {0, 1});
      var bound = new LinkedHashMap<MemoryScope, Principal>();
      bound.put(A, Principal.agent("reader", "acme", "a"));
      bound.put(B, Principal.agent("reader", "acme", "b"));
      memory
          .secured()
          .isolation(
              new com.integrallis.memory.api.security.IsolationPolicy(
                  false, false, true, List.of()));
      assertThat(memory.recall(bound, "alpha connects traverses", 1, MemoryFilter.any(), false))
          .extracting(MemoryRecord::id)
          .containsExactly("first");
      memory
          .secured()
          .isolation(
              new com.integrallis.memory.api.security.IsolationPolicy(
                  false,
                  false,
                  true,
                  List.of(
                      new com.integrallis.memory.api.security.AgentGrant("reader", "planner", 1))));
      var capped = memory.recall(bound, "alpha connects traverses", 1, MemoryFilter.any(), false);
      assertThat(
              capped.stream().filter(r -> r.scope().agentId().orElse("").equals("planner")).count())
          .isLessThanOrEqualTo(1L);
      memory
          .secured()
          .isolation(
              new com.integrallis.memory.api.security.IsolationPolicy(
                  false,
                  false,
                  true,
                  List.of(
                      new com.integrallis.memory.api.security.AgentGrant("reader", "planner", 2))));
      assertThat(memory.recall(bound, "alpha connects traverses", 1, MemoryFilter.any(), false))
          .extracting(MemoryRecord::id)
          .containsExactly("first", "bridge", "leaf");
    }
  }

  @Test
  void oneGrantCapCoversAllPartitionsAndBothRecallPhases() {
    for (int hops : new int[] {0, 3}) {
      try (var memory =
          Memory.builder()
              .embedder(EMBEDDER)
              .clock(Clock.fixed(NOW, ZoneOffset.UTC))
              .retrieval(
                  RetrievalSettings.defaults().withGraphHops(hops).withNarratedExpansion(false))
              .build()) {
        memory
            .engine()
            .remember(claim("first", A.withAgent("planner"), "alpha", "bravo"), new float[] {1, 0});
        memory
            .engine()
            .remember(
                claim("bridge", B.withAgent("planner"), "bravo", "charlie"), new float[] {0, 1});
        var bound = new LinkedHashMap<MemoryScope, Principal>();
        bound.put(A, Principal.agent("reader", "acme", "a"));
        bound.put(B, Principal.agent("reader", "acme", "b"));
        for (int cap : new int[] {1, 2}) {
          memory
              .secured()
              .isolation(
                  new com.integrallis.memory.api.security.IsolationPolicy(
                      false,
                      false,
                      true,
                      List.of(
                          new com.integrallis.memory.api.security.AgentGrant(
                              "reader", "planner", cap))));
          var result =
              memory.recall(bound, "alpha connects", hops == 0 ? 2 : 1, MemoryFilter.any(), false);
          assertThat(result)
              .as("hops=%s cap=%s", hops, cap)
              .extracting(MemoryRecord::id)
              .containsExactlyElementsOf(cap == 1 ? List.of("first") : List.of("first", "bridge"));
        }
      }
    }
  }

  @Test
  void exhaustedSharedGrantStillBackfillsTheReadersOwnDeeperRecord() {
    try (var memory = memory()) {
      memory
          .engine()
          .remember(
              record("primary", A.withAgent("planner"), "ledger cutover"), new float[] {1, 0});
      for (int i = 0; i < 50; i++)
        memory
            .engine()
            .remember(
                record("borrowed-" + i, B.withAgent("planner"), "ledger cutover"),
                new float[] {1, 0});
      memory
          .engine()
          .remember(
              record("own", B.withAgent("reader"), "The ledger cutover is approved."),
              new float[] {0, 1});
      var bound = new LinkedHashMap<MemoryScope, Principal>();
      bound.put(A, Principal.agent("reader", "acme", "a"));
      bound.put(B, Principal.agent("reader", "acme", "b"));
      memory
          .secured()
          .isolation(
              new com.integrallis.memory.api.security.IsolationPolicy(
                  false,
                  false,
                  true,
                  List.of(
                      new com.integrallis.memory.api.security.AgentGrant("reader", "planner", 1))));
      assertThat(memory.recall(bound, "ledger cutover", 2, MemoryFilter.any(), false))
          .extracting(MemoryRecord::id)
          .containsExactly("primary", "own");
    }
  }

  @Test
  void separatelyBoundReadersHaveIndependentGrantBudgets() {
    try (var memory = memory()) {
      memory
          .engine()
          .remember(record("first", A.withAgent("planner"), "ledger cutover"), new float[] {1, 0});
      memory
          .engine()
          .remember(record("second", B.withAgent("planner"), "ledger cutover"), new float[] {1, 0});
      var bound = new LinkedHashMap<MemoryScope, Principal>();
      bound.put(A, Principal.agent("reader", "acme", "a"));
      bound.put(B, Principal.agent("other-reader", "acme", "b"));
      memory
          .secured()
          .isolation(
              new com.integrallis.memory.api.security.IsolationPolicy(
                  false,
                  false,
                  true,
                  List.of(
                      new com.integrallis.memory.api.security.AgentGrant("reader", "planner", 1),
                      new com.integrallis.memory.api.security.AgentGrant(
                          "other-reader", "planner", 1))));
      assertThat(memory.recall(bound, "ledger cutover", 2, MemoryFilter.any(), false))
          .extracting(MemoryRecord::id)
          .containsExactly("first", "second");
    }
  }

  @Test
  void validationStillRunsBeforeDecidingWhetherTheTeamMustBackfill() {
    try (var memory = memory()) {
      memory
          .engine()
          .remember(record("refuted", A, "Outdated primary answer."), new float[] {1, 0});
      memory.engine().remember(record("valid", B, "Current team answer."), new float[] {1, 0});
      memory
          .secured()
          .validator(
              new com.integrallis.memory.api.provenance.Validator() {
                @Override
                public String id() {
                  return "team-test-validator";
                }

                @Override
                public com.integrallis.memory.api.provenance.Validation validate(
                    MemoryRecord record, Instant now) {
                  return new com.integrallis.memory.api.provenance.Validation(
                      record.id().equals("refuted")
                          ? com.integrallis.memory.api.provenance.Validation.Outcome.REFUTED
                          : com.integrallis.memory.api.provenance.Validation.Outcome.CONFIRMED,
                      "test");
                }
              });
      assertThat(memory.recall(callers(A, B), "answer", 1, MemoryFilter.any(), false))
          .extracting(MemoryRecord::id)
          .containsExactly("valid");
    }
  }
}
