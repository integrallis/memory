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
import com.integrallis.memory.api.security.AccessPolicy;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.security.Sensitivity;
import com.integrallis.memory.core.MemoryStore;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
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
}
