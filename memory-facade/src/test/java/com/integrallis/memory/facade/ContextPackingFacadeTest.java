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
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.packing.PackingStrategy;
import com.integrallis.memory.api.security.Principal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * The facade builder carries the context packing (#73): strategy and budget, greedy with no ceiling
 * unless set, and {@link Memory#packContext} applies them to what recall returned.
 */
class ContextPackingFacadeTest {

  static final Principal WHO = Principal.user("jordan", "acme");
  static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  static final List<String> BODIES =
      List.of(
          "Release checklist for the payments service\nStep one: freeze the branch. Step two: run"
              + " the migration dry run. Step three: page the on-call engineer.",
          "Jordan's travel preferences\nAisle seat, no red-eye flights, trains under four hours.");

  static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var i = BODIES.indexOf(text);
          if (i >= 0) {
            var vector = new float[3];
            vector[i] = 1;
            return vector;
          }
          return new float[] {0.7f, 0.7f, 0};
        }

        @Override
        public int dimension() {
          return 3;
        }
      };

  private static List<MemoryRecord> seed(Memory memory) {
    for (var i = 0; i < BODIES.size(); i++) {
      memory.remember(
          WHO,
          MemoryRecord.create(
              "m" + i, SCOPE, "semantic", BODIES.get(i), Map.of("authority", "AGENT"), T0));
    }
    return memory.recall(WHO, SCOPE, "What should I remember?", 5);
  }

  @Test
  void sliceDiagnosticsCountOnlyReadableCandidates() {
    var policy =
        com.integrallis.memory.api.packing.BudgetSlices.read(
            new java.io.StringReader(
                "version=privacy-v1\nfallback=facts\nshares.GENERAL=facts:1000\noverflow=facts,evidence,history,recent-turns\n"));
    try (var memory =
        Memory.builder()
            .embedder(EMBEDDER)
            .contextPacking(PackingStrategy.GREEDY, 1000)
            .contextSlices(policy)
            .build()) {
      var mine = seed(memory);
      var other = MemoryScope.of("globex", "sam");
      var stranger = Principal.user("sam", "globex");
      memory.remember(
          stranger,
          MemoryRecord.create(
              "hidden",
              other,
              "semantic",
              "Private foreign note",
              Map.of("authority", "HUMAN"),
              T0));
      var hidden = memory.get(stranger, other, "hidden").orElseThrow();
      var candidates = new java.util.ArrayList<MemoryRecord>();
      candidates.add(hidden);
      candidates.addAll(mine);
      var packed = memory.packContext(WHO, candidates, "What should I remember?");
      assertThat(packed.included()).containsExactlyElementsOf(mine);
      assertThat(packed.dropped()).isEmpty();
      assertThat(packed.text()).doesNotContain("Private foreign note", "hidden");
      var counted =
          packed.allocation().orElseThrow().slices().values().stream()
              .mapToInt(com.integrallis.memory.api.packing.SliceAllocation.Slice::candidateCount)
              .sum();
      assertThat(counted).isEqualTo(mine.size());
    }
  }

  @Test
  void unsetIsGreedyWithNoCeiling() {
    try (var memory = Memory.builder().embedder(EMBEDDER).build()) {
      var packed = memory.packContext(WHO, seed(memory));
      assertThat(packed.strategy()).isEqualTo(PackingStrategy.GREEDY);
      assertThat(packed.budgetTokens()).isZero();
      assertThat(packed.text()).contains(BODIES.get(0), BODIES.get(1));
      assertThat(packed.dropped()).isEmpty();
    }
  }

  @Test
  void theIndexStrategyFromTheBuilderReachesPackContext() {
    try (var memory =
        Memory.builder().embedder(EMBEDDER).contextPacking(PackingStrategy.INDEX, 200).build()) {
      var packed = memory.packContext(WHO, seed(memory));
      assertThat(packed.strategy()).isEqualTo(PackingStrategy.INDEX);
      assertThat(packed.budgetTokens()).isEqualTo(200);
      assertThat(packed.text())
          .contains("[m0] (semantic) Release checklist for the payments service")
          .contains("[m1] (semantic) Jordan's travel preferences")
          .doesNotContain("Step one");
      assertThat(packed.tokensUsed()).isLessThanOrEqualTo(200);
    }
  }

  @Test
  void aMemoryTheCallerMayNotReadIsNeitherPackedNorNamedAsDropped() {
    try (var memory = Memory.builder().embedder(EMBEDDER).build()) {
      var mine = seed(memory);
      var otherScope = MemoryScope.of("globex", "sam");
      var theirs =
          MemoryRecord.create(
              "theirs",
              otherScope,
              "semantic",
              "Sam's private note",
              Map.of("authority", "AGENT"),
              T0);
      memory.remember(Principal.user("sam", "globex"), theirs);
      var stored = memory.get(Principal.user("sam", "globex"), otherScope, "theirs").orElseThrow();
      var ranked = new java.util.ArrayList<MemoryRecord>();
      ranked.add(stored);
      ranked.addAll(mine);

      var packed = memory.packContext(WHO, ranked);

      assertThat(packed.text()).doesNotContain("Sam's private note");
      assertThat(packed.included()).extracting(MemoryRecord::id).doesNotContain("theirs");
      assertThat(packed.dropped()).extracting(MemoryRecord::id).doesNotContain("theirs");
      assertThat(packed.included()).hasSize(mine.size());
    }
  }

  @Test
  void aNegativeBudgetIsRefused() {
    assertThatIllegalArgumentException()
        .isThrownBy(() -> Memory.builder().contextPacking(PackingStrategy.GREEDY, -1));
  }

  @Test
  void packingKeepsScopedIdentitiesAfterFilteringAnUnreadableCollision() {
    var team = MemoryScope.of("acme", "team");
    var other = MemoryScope.of("globex", "team");
    var reader =
        new Principal(WHO.id(), WHO.type(), WHO.tenantId(), Set.of("team"), WHO.clearance());
    for (var strategy : PackingStrategy.values()) {
      try (var memory =
          Memory.builder().embedder(EMBEDDER).contextPacking(strategy, 1000).build()) {
        var personal =
            MemoryRecord.create(
                "same", SCOPE, "semantic", "Personal decision.", Map.of("authority", "HUMAN"), T0);
        var shared =
            MemoryRecord.create(
                "same", team, "semantic", "Team decision.", Map.of("authority", "HUMAN"), T0);
        var hidden =
            MemoryRecord.create(
                "same", other, "semantic", "Foreign decision.", Map.of("authority", "HUMAN"), T0);
        memory.remember(WHO, personal);
        memory.remember(Principal.user("team", "acme"), shared);
        memory.remember(Principal.user("team", "globex"), hidden);
        var storedPersonal = memory.get(WHO, SCOPE, "same").orElseThrow();
        var storedTeam = memory.get(Principal.user("team", "acme"), team, "same").orElseThrow();
        var storedHidden =
            memory.get(Principal.user("team", "globex"), other, "same").orElseThrow();

        var packed = memory.packContext(reader, List.of(storedHidden, storedPersonal, storedTeam));

        assertThat(packed.included())
            .as("%s", strategy)
            .containsExactly(storedPersonal, storedTeam);
        assertThat(packed.dropped()).isEmpty();
        assertThat(packed.text())
            .contains("Personal decision.", "Team decision.")
            .doesNotContain("Foreign decision.");
      }
    }
  }
}
