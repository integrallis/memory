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
import com.integrallis.memory.api.inference.Summarizer;
import com.integrallis.memory.api.model.Derivation;
import com.integrallis.memory.api.model.DerivedSourcePolicy;
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.core.consolidation.Consolidation;
import com.integrallis.memory.core.dreaming.Change;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * #609: an accepted dream proposal that closes a record reaches every consolidation tier over the
 * segment, as a deduplication or a deletion does (#567). A dreamed duplicate merge ({@code
 * SUPERSEDE} with a survivor) closes its target through {@code retireInFavourOf}, and a dreamed
 * stale invalidation ({@code INVALIDATE}) closes its target through {@code invalidate}; neither
 * path reported to the tiers, so the section that condensed the target stayed current beside the
 * survivor, or kept serving what the user had said was wrong.
 *
 * <p>The derived-source policy is {@code flag}, under which the store's own cascade leaves the
 * section alone, so only the tier can re-derive it. The summariser is verbatim, so a section's text
 * is exactly what reached the tier.
 */
class DreamedRetirementsReachTierTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final Principal SELF = Principal.user("jordan", "acme");
  private static final Principal TIER = Principal.agent("consolidation", "acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant LATER = T0.plusSeconds(86_400);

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

  private static final Summarizer VERBATIM = (texts, instruction) -> String.join("\n", texts);

  private static Memory memory(String stage) {
    var memory =
        Memory.builder()
            .embedder(EMBEDDER)
            .clock(Clock.fixed(LATER, ZoneOffset.UTC))
            .dreamStages(List.of(stage))
            .build();
    memory.engine().derivedSourcePolicy(DerivedSourcePolicy.FLAG);
    return memory;
  }

  private static void store(
      Memory memory, Consolidation tier, String id, String text, String topic, int second) {
    var at = T0.plusSeconds(second);
    var decision =
        memory.remember(
            SELF,
            MemoryRecord.create(
                id, JORDAN, "semantic", text, Map.of("authority", "AGENT", "topics", topic), at));
    tier.onAdmission(decision, at);
  }

  private static List<MemoryRecord> currentSections(Memory memory) {
    return memory.engine().records(JORDAN).stream()
        .filter(record -> record.typeId().equals(Consolidation.SECTION_TYPE))
        .filter(record -> record.validity().isOpenValidity())
        .filter(record -> record.validity().isCurrentRecord())
        .toList();
  }

  /** Every source id the current sections condense, once per section that condenses it. */
  private static List<String> condensed(Memory memory) {
    var out = new ArrayList<String>();
    for (var section : currentSections(memory)) {
      out.addAll(
          List.of(section.metadata().getOrDefault(Derivation.DERIVED_FROM_KEY, "").split(",")));
    }
    return out;
  }

  @Test
  void anAcceptedDreamedMergeLeavesTheTierAndTheSurvivorIsCondensedOnce() {
    try (var memory = memory("duplicate-merge")) {
      var tier = memory.consolidation(TIER, JORDAN, VERBATIM, 2, 50);
      // first and bike in one section, second (the copy) and chess in another.
      store(memory, tier, "first", "Jordan prefers email.", "a", 1);
      store(memory, tier, "bike", "Jordan bought a red bike.", "c", 2);
      store(memory, tier, "second", "Jordan prefers email.", "b", 3);
      store(memory, tier, "chess", "Jordan plays chess on Fridays.", "d", 4);
      assertThat(condensed(memory)).containsExactlyInAnyOrder("first", "bike", "second", "chess");

      var proposal = memory.dream(SELF, JORDAN);
      assertThat(proposal.changes())
          .singleElement()
          .satisfies(
              c -> {
                assertThat(c.target()).hasValue("second");
                assertThat(c.survivor()).hasValue("first");
              });
      var accepted = memory.acceptProposal(SELF, JORDAN, proposal.id());
      assertThat(accepted.applied().getFirst().outcome()).isEqualTo("superseded by first");

      assertThat(condensed(memory))
          .as("sources of the current sections after the dreamed merge")
          .doesNotContain("second")
          .doesNotHaveDuplicates()
          .containsExactlyInAnyOrder("first", "bike", "chess");
      // The facade holds its tiers weakly: keep this one reachable throughout.
      java.lang.ref.Reference.reachabilityFence(tier);
    }
  }

  @Test
  void anAcceptedDreamedInvalidationLeavesTheTier() {
    try (var memory = memory("stale-invalidation")) {
      var tier = memory.consolidation(TIER, JORDAN, VERBATIM, 2, 50);
      store(memory, tier, "berlin", "Jordan lives in Berlin.", "a", 1);
      store(memory, tier, "bike", "Jordan bought a red bike.", "c", 2);
      assertThat(condensed(memory)).containsExactlyInAnyOrder("berlin", "bike");
      memory.append(
          SessionOwner.of(JORDAN.withSession("s1")),
          JORDAN.withSession("s1"),
          MemoryMessage.user("No, Jordan lives in Berlin.", T0.plusSeconds(60)));

      var proposal = memory.dream(SELF, JORDAN);
      assertThat(proposal.changes())
          .singleElement()
          .satisfies(
              c -> {
                assertThat(c.operation()).isEqualTo(Change.Operation.INVALIDATE);
                assertThat(c.target()).hasValue("berlin");
              });
      var accepted = memory.acceptProposal(SELF, JORDAN, proposal.id());
      assertThat(accepted.applied().getFirst().outcome()).isEqualTo("invalidated");

      assertThat(condensed(memory))
          .as("sources of the current sections after the dreamed invalidation")
          .containsExactly("bike");
      assertThat(currentSections(memory))
          .extracting(MemoryRecord::content)
          .noneMatch(text -> text.contains("Berlin"));
      // The facade holds its tiers weakly: keep this one reachable throughout.
      java.lang.ref.Reference.reachabilityFence(tier);
    }
  }

  /**
   * The merge's stand-in rule (#532) through the facade (#609): the tier condensed the copy but was
   * never offered the survivor, so when the copy is merged away the survivor is condensed in its
   * place and what the tier covered it still covers.
   */
  @Test
  void aMergedCopysSurvivorTheTierNeverHeldStandsInForIt() {
    try (var memory = memory("duplicate-merge")) {
      var tier = memory.consolidation(TIER, JORDAN, VERBATIM, 2, 50);
      // The survivor is stored without being offered to the tier.
      memory.remember(
          SELF,
          MemoryRecord.create(
              "first",
              JORDAN,
              "semantic",
              "Jordan prefers email.",
              Map.of("authority", "AGENT", "topics", "a"),
              T0));
      store(memory, tier, "second", "Jordan prefers email.", "b", 1);
      store(memory, tier, "bike", "Jordan bought a red bike.", "c", 2);
      assertThat(condensed(memory)).containsExactlyInAnyOrder("second", "bike");

      var proposal = memory.dream(SELF, JORDAN);
      memory.acceptProposal(SELF, JORDAN, proposal.id());
      tier.flush(LATER);

      assertThat(condensed(memory))
          .as("sources of the current sections after the merge")
          .doesNotContain("second")
          .doesNotHaveDuplicates()
          .contains("first", "bike");
      // The facade holds its tiers weakly: keep this one reachable throughout.
      java.lang.ref.Reference.reachabilityFence(tier);
    }
  }
}
