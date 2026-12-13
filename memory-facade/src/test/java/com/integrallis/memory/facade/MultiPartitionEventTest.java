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

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.security.AccessMode;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.temporal.InvalidationEvent;
import com.integrallis.memory.api.temporal.InvalidationReason;
import com.integrallis.memory.api.temporal.StaleEventException;
import com.integrallis.memory.core.graph.ClaimTrunk;
import com.integrallis.memory.core.graph.TrunkStrategy;
import com.integrallis.memory.security.SecuredMemoryStore;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class MultiPartitionEventTest {
  private static final MemoryScope A = MemoryScope.of("acme", "a");
  private static final MemoryScope B = MemoryScope.of("acme", "b");
  private static final Principal PA = Principal.service("deploy", "acme", "a");
  private static final Principal PB = Principal.service("deploy", "acme", "b");
  private static final Map<MemoryScope, Principal> CALLERS = Map.of(A, PA, B, PB);
  private static final Instant NOW = Instant.parse("2026-12-01T00:00:00Z");
  private static final InvalidationEvent EVENT =
      new InvalidationEvent(
          "ci",
          "payments",
          "release",
          InvalidationReason.SUPERSEDED,
          NOW,
          NOW,
          WriteAuthority.HOOK,
          "deploy-8");

  private static Memory memory() {
    var memory =
        Memory.builder()
            .clock(Clock.fixed(NOW.plusSeconds(60), ZoneOffset.UTC))
            .embedder(
                new Embedder() {
                  public float[] embed(String text) {
                    return new float[] {1, 0};
                  }

                  public int dimension() {
                    return 2;
                  }
                })
            .build();
    CALLERS.forEach(
        (scope, who) ->
            memory.remember(
                who,
                MemoryRecord.create(
                    "release",
                    scope,
                    "semantic",
                    "Payments uses release seven.",
                    Map.of(
                        "subject",
                        "payments",
                        "predicate",
                        "release",
                        "object",
                        "seven",
                        "authority",
                        "HOOK"),
                    NOW.minusSeconds(60))));
    return memory;
  }

  private static boolean open(Memory memory, MemoryScope scope) {
    return memory.engine().get(scope, "release").orElseThrow().validity().isOpenValidity();
  }

  @Test
  void previewChangesNothingAndApplyClosesBothPartitions() {
    try (var memory = memory()) {
      var preview = memory.previewEvent(CALLERS, EVENT);
      assertThat(preview.partitions()).hasSize(2);
      preview.partitions().values().forEach(p -> assertThat(p.ids()).containsExactly("release"));
      assertThat(open(memory, A)).isTrue();
      assertThat(open(memory, B)).isTrue();
      assertThat(memory.applyEvent(CALLERS, preview)).hasSize(2);
      assertThat(open(memory, A)).isFalse();
      assertThat(open(memory, B)).isFalse();
      var invalidation =
          memory
              .engine()
              .get(A, "release")
              .orElseThrow()
              .validity()
              .invalidations()
              .iterator()
              .next();
      assertThat(invalidation.at()).isEqualTo(NOW);
      assertThat(invalidation.recordedAt()).isEqualTo(NOW.plusSeconds(60));
      assertThatThrownBy(() -> memory.applyEvent(CALLERS, preview))
          .isInstanceOf(StaleEventException.class);
    }
  }

  @Test
  void aPermissionChangeRefusesTheEntireApplyBeforeAnyRetirement() {
    try (var memory = memory()) {
      var preview = memory.previewEvent(CALLERS, EVENT);
      var last = preview.partitions().keySet().stream().toList().getLast();
      memory.attach(CALLERS.get(last), last, AccessMode.READ_ONLY);
      assertThatThrownBy(() -> memory.applyEvent(CALLERS, preview))
          .isInstanceOf(SecuredMemoryStore.ReadOnlyAttachmentException.class);
      assertThat(open(memory, A)).isTrue();
      assertThat(open(memory, B)).isTrue();
      assertThatThrownBy(() -> memory.previewEvent(CALLERS, EVENT))
          .isInstanceOf(SecuredMemoryStore.ReadOnlyAttachmentException.class);
    }
  }

  @Test
  void aChangedPartitionRefusesTheEntireApplyBeforeAnyRetirement() {
    try (var memory = memory()) {
      var preview = memory.previewEvent(CALLERS, EVENT);
      var last = preview.partitions().keySet().stream().toList().getLast();
      memory.remember(
          CALLERS.get(last),
          MemoryRecord.create(
              "other", last, "semantic", "A separate note.", Map.of("authority", "HOOK"), NOW));
      assertThatThrownBy(() -> memory.applyEvent(CALLERS, preview))
          .isInstanceOf(StaleEventException.class);
      assertThat(open(memory, A)).isTrue();
      assertThat(open(memory, B)).isTrue();
    }
  }

  @Test
  void anUnreadableMatchingRecordInTheLastPartitionPreventsAllRetirements() {
    try (var memory = memory()) {
      var preview = memory.previewEvent(CALLERS, EVENT);
      var last = preview.partitions().keySet().stream().toList().getLast();
      memory
          .engine()
          .remember(
              MemoryRecord.create(
                      "private",
                      last,
                      "semantic",
                      "Private deployment fact.",
                      Map.of("subject", "payments", "predicate", "release", "authority", "HOOK"),
                      NOW)
                  .withAccess(
                      com.integrallis.memory.api.security.AccessPolicy.ownedBy("someone-else")),
              new float[] {0, 1});
      assertThatThrownBy(() -> memory.applyEvent(CALLERS, preview))
          .isInstanceOf(SecuredMemoryStore.AccessDeniedException.class);
      assertThat(open(memory, A)).isTrue();
      assertThat(open(memory, B)).isTrue();
      assertThatThrownBy(() -> memory.previewEvent(CALLERS, EVENT))
          .isInstanceOf(SecuredMemoryStore.AccessDeniedException.class);
    }
  }

  @ParameterizedTest
  @EnumSource(
      value = InvalidationReason.class,
      names = {"SUPERSEDED", "FORGOTTEN"})
  void aBatchRefreshesTrunksInEveryPartitionWhilePreservingUnrelatedClaims(
      InvalidationReason reason) {
    try (var memory = memory()) {
      CALLERS.forEach(
          (scope, who) -> {
            memory.remember(
                who,
                MemoryRecord.create(
                    "region",
                    scope,
                    "semantic",
                    "Payments runs in Phoenix.",
                    Map.of(
                        "subject",
                        "payments",
                        "predicate",
                        "region",
                        "object",
                        "Phoenix",
                        "authority",
                        "HOOK"),
                    NOW.minusSeconds(30)));
            memory.rebuildTrunks(who, scope, TrunkStrategy.fixed(3), 3, 40, NOW.plusSeconds(60));
            assertThat(currentTrunks(memory, scope)).contains("release: seven [current]");
          });
      var event =
          new InvalidationEvent(
              "ci", "payments", "release", reason, NOW, NOW, WriteAuthority.HOOK, "deploy-8");
      memory.applyEvent(CALLERS, memory.previewEvent(CALLERS, event));
      for (var scope : CALLERS.keySet()) {
        var trunks = currentTrunks(memory, scope);
        assertThat(trunks)
            .contains("region: Phoenix [current]")
            .doesNotContain("release: seven [current]");
        if (reason == InvalidationReason.SUPERSEDED) {
          assertThat(trunks).contains("seven", "[until ");
        } else {
          assertThat(trunks).doesNotContain("seven");
        }
        assertThat(memory.engine().get(scope, "release")).isPresent();
      }
    }
  }

  private static String currentTrunks(Memory memory, MemoryScope scope) {
    return memory.engine().records(scope).stream()
        .filter(r -> r.typeId().equals(ClaimTrunk.TRUNK_TYPE))
        .filter(r -> r.validity().isOpenValidity() && r.validity().isCurrentRecord())
        .map(MemoryRecord::content)
        .collect(java.util.stream.Collectors.joining("\n"));
  }
}
