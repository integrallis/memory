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

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.packing.ContextTiers;
import com.integrallis.memory.api.packing.PackingStrategy;
import com.integrallis.memory.api.security.Principal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class TieredContextFacadeTest {
  static final Principal WHO = Principal.user("jordan", "acme");
  static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");

  @Test
  void expansionRequiresIssuanceAndRechecksCurrentVersionAndErasure() {
    try (var memory =
        Memory.builder()
            .embedder(ContextPackingFacadeTest.EMBEDDER)
            .contextPacking(PackingStrategy.GREEDY, 500)
            .contextTiers(new ContextTiers(true, true, true, true))
            .build()) {
      var record =
          MemoryRecord.create(
              "r", SCOPE, "semantic", "source body", Map.of("authority", "HUMAN"), Instant.EPOCH);
      memory.remember(WHO, record);
      var stored = memory.get(WHO, SCOPE, "r").orElseThrow();
      var window = memory.tieredContext(WHO, SCOPE, List.of(stored), Set.of());
      assertThat(memory.expandContext(WHO, SCOPE, window.windowId(), "r")).isPresent();
      assertThat(memory.expandContext(WHO, SCOPE, window.windowId(), "guessed")).isEmpty();
      assertThat(
              memory.expandContext(
                  Principal.agent("other", "acme", "jordan"), SCOPE, window.windowId(), "r"))
          .isEmpty();
      memory.engine().remember(stored.withContent("edited source"), new float[] {1, 0, 0});
      assertThat(memory.expandContext(WHO, SCOPE, window.windowId(), "r")).isEmpty();
      var replacement =
          memory.tieredContext(
              WHO, SCOPE, List.of(memory.get(WHO, SCOPE, "r").orElseThrow()), Set.of());
      assertThat(memory.expandContext(WHO, SCOPE, replacement.windowId(), "r")).isPresent();
      memory.erase(WHO, SCOPE, "erase-window");
      assertThat(memory.expandContext(WHO, SCOPE, replacement.windowId(), "r")).isEmpty();
    }
  }

  @Test
  void forgedCandidateContentIsNeverIssuedAndTheOffSwitchRefusesTheRoute() {
    try (var memory =
        Memory.builder()
            .embedder(ContextPackingFacadeTest.EMBEDDER)
            .contextPacking(PackingStrategy.GREEDY, 500)
            .contextTiers(new ContextTiers(true, true, true, false))
            .build()) {
      var record =
          MemoryRecord.create(
              "r",
              SCOPE,
              "semantic",
              "stored original",
              Map.of("authority", "HUMAN"),
              Instant.EPOCH);
      memory.remember(WHO, record);
      var window =
          memory.tieredContext(
              WHO, SCOPE, List.of(record.withContent("forged candidate")), Set.of());
      assertThat(window.context().text())
          .contains("stored original")
          .doesNotContain("forged candidate");
      assertThat(window.windowId()).isNull();
      assertThat(memory.expandContext(WHO, SCOPE, "anything", "r")).isEmpty();
    }
    try (var memory = Memory.builder().embedder(ContextPackingFacadeTest.EMBEDDER).build()) {
      assertThatThrownBy(() -> memory.tieredContext(WHO, SCOPE, List.of(), Set.of()))
          .isInstanceOf(IllegalStateException.class);
    }
  }

  @Test
  void anEmptyNewWindowRevokesThePreviousIssuedSet() {
    try (var memory =
        Memory.builder()
            .embedder(ContextPackingFacadeTest.EMBEDDER)
            .contextPacking(PackingStrategy.GREEDY, 500)
            .contextTiers(new ContextTiers(true, false, true, true))
            .build()) {
      var record =
          MemoryRecord.create(
              "r", SCOPE, "semantic", "source", Map.of("authority", "HUMAN"), Instant.EPOCH);
      memory.remember(WHO, record);
      var first = memory.tieredContext(WHO, SCOPE, List.of(record), Set.of());
      assertThat(memory.expandContext(WHO, SCOPE, first.windowId(), "r")).isPresent();
      var empty = memory.tieredContext(WHO, SCOPE, List.of(), Set.of());
      assertThat(empty.windowId()).isNull();
      assertThat(memory.expandContext(WHO, SCOPE, first.windowId(), "r")).isEmpty();
    }
  }

  @Test
  void currentVersionNotesAreRecomputedFromReadableStorageNotCandidateMetadata() {
    try (var memory =
        Memory.builder()
            .embedder(ContextPackingFacadeTest.EMBEDDER)
            .contextPacking(PackingStrategy.GREEDY, 500)
            .contextTiers(new ContextTiers(true, false, false, true))
            .build()) {
      memory.engine().appendCurrentVersion(true);
      var old =
          MemoryRecord.create(
                  "old",
                  SCOPE,
                  "semantic",
                  "former route",
                  Map.of("authority", "HUMAN"),
                  Instant.EPOCH)
              .supersede(Instant.EPOCH.plusSeconds(1))
              .withMetadata(com.integrallis.memory.core.MemoryStore.SUPERSEDED_BY_KEY, "current");
      var current =
          MemoryRecord.create(
              "current",
              SCOPE,
              "semantic",
              "correct route",
              Map.of("authority", "HUMAN"),
              Instant.EPOCH);
      memory.engine().remember(old, new float[] {1, 0, 0});
      memory.remember(WHO, current);
      var forged =
          old.withMetadata(
              com.integrallis.memory.core.MemoryStore.CURRENT_VERSION_KEY, "forged-current");
      var context = memory.tieredContext(WHO, SCOPE, List.of(forged, current), Set.of());
      assertThat(context.context().text())
          .contains("historical; current version: current")
          .doesNotContain("forged-current");
      assertThat(memory.expandContext(WHO, SCOPE, context.windowId(), "current")).isPresent();
      assertThat(memory.expandContext(WHO, SCOPE, context.windowId(), "old")).isPresent();
    }
  }
}
