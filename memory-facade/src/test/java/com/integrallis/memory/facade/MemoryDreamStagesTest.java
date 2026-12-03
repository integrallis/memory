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
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.core.dreaming.Change;
import com.integrallis.memory.core.dreaming.Dream;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * #28 through the facade builder: the named built-in stages are the job a run calls, the cadence
 * reports them, and a stage left out proposes nothing on the fixture built for it.
 */
class MemoryDreamStagesTest {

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

  private static Memory.Builder builder() {
    return Memory.builder().embedder(EMBEDDER).clock(CLOCK);
  }

  /** A memory, and a live session in which the user says it is wrong. */
  private static void staleFixture(Memory memory) {
    memory.remember(
        SELF,
        MemoryRecord.create(
            "berlin",
            JORDAN,
            "semantic",
            "Jordan lives in Berlin.",
            Map.of("authority", "AGENT"),
            T0));
    memory.append(
        JORDAN.withSession("s1"),
        MemoryMessage.user("No, Jordan lives in Berlin.", T0.plusSeconds(60)));
  }

  @Test
  void aNamedStageIsTheJobARunCallsAndTheCadenceReportsIt() {
    try (var memory = builder().dreamStages(List.of("stale-invalidation")).build()) {
      assertThat(memory.dreaming().dreamStages()).hasValue(List.of("stale-invalidation"));
      assertThat(memory.dreaming().dreamDescription()).isEqualTo("configured");
      staleFixture(memory);
      var proposal = memory.dream(SELF, JORDAN);
      assertThat(proposal.stages()).containsExactly("stale-invalidation");
      assertThat(proposal.changes())
          .singleElement()
          .satisfies(
              change -> {
                assertThat(change.operation()).isEqualTo(Change.Operation.INVALIDATE);
                assertThat(change.target()).hasValue("berlin");
                assertThat(change.deliberation().stage()).isEqualTo("stale-invalidation");
              });
    }
  }

  @Test
  void withoutStagesTheSameFixtureProposesNothing() {
    try (var memory = builder().build()) {
      assertThat(memory.dreaming().dreamStages()).hasValue(List.of("identity"));
      staleFixture(memory);
      var proposal = memory.dream(SELF, JORDAN);
      assertThat(proposal.stages()).containsExactly("identity");
      assertThat(proposal.changes()).isEmpty();
    }
  }

  @Test
  void aStageNotNamedDoesNotRunEvenWhenItsFixtureIsPresent() {
    try (var memory = builder().dreamStages(List.of("verification-backfill")).build()) {
      staleFixture(memory);
      var proposal = memory.dream(SELF, JORDAN);
      assertThat(proposal.stages()).containsExactly("verification-backfill");
      assertThat(proposal.changes()).isEmpty();
    }
  }

  @Test
  void stagesAndADreamTogetherAreRefusedAtBuild() {
    assertThatIllegalStateException()
        .isThrownBy(
            () ->
                builder().dream(Dream.noop(CLOCK)).dreamStages(List.of("duplicate-merge")).build())
        .withMessageContaining("duplicate-merge");
  }

  @Test
  void anUnknownStageIsRefusedAtBuild() {
    assertThatIllegalArgumentException()
        .isThrownBy(() -> builder().dreamStages(List.of("dedup")).build())
        .withMessageContaining("'dedup'");
  }

  @Test
  void anAcceptedMergeLeavesTheSurvivorAloneCurrentAndTheNextRunFindsNothing() {
    try (var memory = builder().dreamStages(List.of("duplicate-merge")).build()) {
      memory.remember(SELF, note("first", "Jordan prefers email.", "a"));
      memory.remember(SELF, note("second", "Jordan prefers email.", "b"));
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
      var closed = memory.engine().get(JORDAN, "second").orElseThrow();
      assertThat(closed.validity().isOpenValidity()).isFalse();
      assertThat(closed.metadata())
          .containsEntry(com.integrallis.memory.core.MemoryStore.SUPERSEDED_BY_KEY, "first");
      assertThat(closed.validity().invalidations().iterator().next().causeContentHash())
          .hasValue(memory.engine().get(JORDAN, "first").orElseThrow().contentHash());
      assertThat(memory.engine().get(JORDAN, "first").orElseThrow().validity().isOpenValidity())
          .isTrue();
      assertThat(memory.dream(SELF, JORDAN).changes()).isEmpty();
    }
  }

  @Test
  void aSurvivorTheSameProposalClosesIsRefusedBeforeAnythingIsWritten() {
    var dream =
        Dream.staged(
            CLOCK,
            List.of(
                new com.integrallis.memory.core.dreaming.DreamStage() {
                  @Override
                  public String name() {
                    return "contradictory";
                  }

                  @Override
                  public List<Change> propose(
                      com.integrallis.memory.core.dreaming.Generation generation,
                      List<com.integrallis.memory.core.dreaming.Transcript> transcripts) {
                    var first = generation.record("first").orElseThrow();
                    var why =
                        com.integrallis.memory.core.dreaming.Deliberation.of(
                            name(),
                            List.of(
                                new com.integrallis.memory.core.dreaming.Citation.RecordInput(
                                    "first", first.contentHash())),
                            "both");
                    return List.of(
                        Change.supersedeBy("second", "first", why),
                        Change.invalidate("first", why));
                  }
                }));
    try (var memory = builder().dream(dream).build()) {
      memory.remember(SELF, note("first", "Jordan prefers email.", "a"));
      memory.remember(SELF, note("second", "Jordan prefers email.", "b"));
      var proposal = memory.dream(SELF, JORDAN);
      var before = com.integrallis.memory.core.dreaming.Generation.of(memory.engine(), JORDAN);
      assertThatThrownBy(() -> memory.acceptProposal(SELF, JORDAN, proposal.id()))
          .isInstanceOf(ProposalReview.ProposalRefusedException.class)
          .hasMessageContaining("keeps first, which the proposal also closes");
      assertThat(
              com.integrallis.memory.core.dreaming.Generation.of(memory.engine(), JORDAN)
                  .stateHash())
          .isEqualTo(before.stateHash());
    }
  }

  private static MemoryRecord note(String id, String text, String topic) {
    return MemoryRecord.create(
        id, JORDAN, "semantic", text, Map.of("authority", "AGENT", "topics", topic), T0);
  }
}
