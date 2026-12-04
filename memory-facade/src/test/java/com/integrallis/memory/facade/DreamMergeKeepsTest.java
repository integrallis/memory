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

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.provenance.Trust;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.core.LifecycleMaintenance;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * An accepted dreamed merge ({@code SUPERSEDE} with a survivor, {@code
 * MemoryStore.retireInFavourOf}) retires under the same rule compaction does (#268's class): never
 * a pinned record, and never a record whose trust is above the survivor's. Before, it retired the
 * target whatever its pin or trust, so a dreamed proposal could close a person's pinned or
 * authoritative memory in favour of a lower-trust restatement that compaction would refuse.
 */
class DreamMergeKeepsTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final Principal SELF = Principal.user("jordan", "acme");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Clock CLOCK = Clock.fixed(T0, ZoneOffset.UTC);

  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var vector = new float[16];
          vector[Math.floorMod(text.hashCode(), 16)] = 1;
          return vector;
        }

        @Override
        public int dimension() {
          return 16;
        }
      };

  private static MemoryRecord note(String id, String topic, Map<String, String> extra) {
    var metadata = new HashMap<String, String>(Map.of("authority", "AGENT", "topics", topic));
    metadata.putAll(extra);
    return MemoryRecord.create(id, JORDAN, "semantic", "Jordan prefers email.", metadata, T0);
  }

  private static Memory memory() {
    return Memory.builder()
        .embedder(EMBEDDER)
        .clock(CLOCK)
        .dreamStages(List.of("duplicate-merge"))
        .build();
  }

  /** Whether a dream now proposes closing {@code target}. */
  private static boolean proposesClosing(Memory memory, String target) {
    return memory.dream(SELF, JORDAN).changes().stream()
        .anyMatch(c -> c.target().filter(target::equals).isPresent());
  }

  private static boolean open(Memory memory, String id) {
    return memory.engine().get(JORDAN, id).orElseThrow().validity().isOpenValidity();
  }

  @Test
  void theControlAnEqualRestatementIsProposed() {
    try (var memory = memory()) {
      memory.remember(SELF, note("first", "a", Map.of()));
      memory.remember(SELF, note("second", "b", Map.of()));
      assertThat(proposesClosing(memory, "second")).isTrue();
    }
  }

  /**
   * Re-review of #489: the stage applies compaction's rule itself, so a target the merge would keep
   * is never proposed, rather than proposed on every run and refused on every acceptance.
   */
  @Test
  void aPinnedTargetIsNeverProposed() {
    try (var memory = memory()) {
      memory.remember(SELF, note("first", "a", Map.of()));
      memory.remember(SELF, note("second", "b", Map.of(LifecycleMaintenance.PINNED_KEY, "true")));
      assertThat(proposesClosing(memory, "second")).isFalse();
      assertThat(proposesClosing(memory, "second")).as("nor on the next run").isFalse();
      assertThat(open(memory, "second")).isTrue();
    }
  }

  @Test
  void aTargetAboveTheSurvivorsTrustIsNeverProposed() {
    try (var memory = memory()) {
      memory.remember(SELF, note("first", "a", Map.of(Trust.TRUST_KEY, "REPORTED")));
      memory.remember(SELF, note("second", "b", Map.of(Trust.TRUST_KEY, "AUTHORITATIVE")));
      assertThat(proposesClosing(memory, "second")).isFalse();
      assertThat(open(memory, "second")).isTrue();
    }
  }

  /**
   * The merge's own write path keeps them too, whoever calls it: a pinned target, and one above the
   * survivor's trust, stay current.
   */
  @Test
  void retireInFavourOfKeepsAPinnedOrHigherTrustTarget() {
    try (var memory = memory()) {
      memory.remember(SELF, note("first", "a", Map.of(Trust.TRUST_KEY, "REPORTED")));
      memory.remember(SELF, note("pinned", "b", Map.of(LifecycleMaintenance.PINNED_KEY, "true")));
      memory.remember(SELF, note("high", "c", Map.of(Trust.TRUST_KEY, "AUTHORITATIVE")));
      var survivorHash = memory.engine().get(JORDAN, "first").orElseThrow().contentHash();
      for (var target : List.of("pinned", "high")) {
        var claim =
            com.integrallis.memory.api.temporal.InvalidationClaim.causedBy(
                T0,
                com.integrallis.memory.api.temporal.InvalidationReason.SUPERSEDED,
                survivorHash,
                SELF.id(),
                T0);
        assertThat(memory.secured().retireInFavourOf(SELF, JORDAN, target, "first", claim))
            .as(target)
            .isFalse();
        assertThat(open(memory, target)).as(target + " still current").isTrue();
      }
    }
  }
}
