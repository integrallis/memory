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

  /** Dreams, requires the merge of {@code target} into {@code survivor}, and accepts it. */
  private static String merge(Memory memory, String target, String survivor) {
    var proposal = memory.dream(SELF, JORDAN);
    assertThat(proposal.changes())
        .as("the fixture yields the merge under test")
        .anySatisfy(
            c -> {
              assertThat(c.target()).hasValue(target);
              assertThat(c.survivor()).hasValue(survivor);
            });
    return memory.acceptProposal(SELF, JORDAN, proposal.id()).applied().getFirst().outcome();
  }

  private static boolean open(Memory memory, String id) {
    return memory.engine().get(JORDAN, id).orElseThrow().validity().isOpenValidity();
  }

  @Test
  void aPinnedTargetIsKept() {
    try (var memory =
        Memory.builder()
            .embedder(EMBEDDER)
            .clock(CLOCK)
            .dreamStages(List.of("duplicate-merge"))
            .build()) {
      memory.remember(SELF, note("first", "a", Map.of()));
      memory.remember(SELF, note("second", "b", Map.of(LifecycleMaintenance.PINNED_KEY, "true")));

      var outcome = merge(memory, "second", "first");

      assertThat(open(memory, "second")).as("the pinned record is still current").isTrue();
      assertThat(outcome).contains("pinned");
    }
  }

  @Test
  void aTargetAboveTheSurvivorsTrustIsKept() {
    try (var memory =
        Memory.builder()
            .embedder(EMBEDDER)
            .clock(CLOCK)
            .dreamStages(List.of("duplicate-merge"))
            .build()) {
      memory.remember(SELF, note("first", "a", Map.of(Trust.TRUST_KEY, "REPORTED")));
      memory.remember(SELF, note("second", "b", Map.of(Trust.TRUST_KEY, "AUTHORITATIVE")));

      var outcome = merge(memory, "second", "first");

      assertThat(open(memory, "second")).as("the authoritative record is still current").isTrue();
      assertThat(outcome).contains("trust");
    }
  }
}
