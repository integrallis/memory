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

import com.integrallis.memory.api.extraction.ExtractedMemory;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.AccessPolicy;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.core.dreaming.Change;
import com.integrallis.memory.core.dreaming.DreamStages;
import com.integrallis.memory.core.dreaming.Generation;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The review of #467's suspicions, each pinned through the facade's real store and acceptance. */
class DreamReview467FixesTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final Principal SELF = Principal.user("jordan", "acme");
  private static final Principal PLANNER = Principal.agent("planner", "acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant T1 = T0.plusSeconds(3600);
  private static final Instant T2 = T0.plusSeconds(7200);
  private static final Clock CLOCK = Clock.fixed(T0.plusSeconds(86_400), ZoneOffset.UTC);

  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var v = new float[16];
          v[Math.floorMod(text.hashCode(), 16)] = 1;
          return v;
        }

        @Override
        public int dimension() {
          return 16;
        }
      };

  private static Memory memory(List<String> stages) {
    return Memory.builder().embedder(EMBEDDER).clock(CLOCK).dreamStages(stages).build();
  }

  private static MemoryRecord record(String id, String text, Instant at) {
    return MemoryRecord.create(
        id, JORDAN, "semantic", text, Map.of("authority", "AGENT", "topics", id), at);
  }

  @Test
  void aConfirmationReachesOnlyWhatWasRecordedBeforeIt() {
    try (var m = memory(List.of("verification-backfill"))) {
      m.append(
          SessionOwner.of(JORDAN.withSession("s1")),
          JORDAN.withSession("s1"),
          MemoryMessage.user("Yes, Jordan drinks green tea.", T1));
      m.remember(SELF, record("later", "Jordan drinks green tea.", T2));
      assertThat(m.dream(SELF, JORDAN).changes()).isEmpty();
    }
  }

  /**
   * A fact extracted from a turn is recorded when extraction runs, possibly after the user already
   * took it back in the same session. It is stated at its source turn, so the retraction reaches
   * it.
   */
  @Test
  void aFactExtractedAfterItsRetractionIsRetractedAsOfItsSourceTurn() {
    try (var m = memory(List.of("stale-invalidation"))) {
      var session = JORDAN.withSession("s1");
      m.append(SELF, session, MemoryMessage.user("Jordan works at Initech.", T1));
      m.extract(
          SELF,
          session,
          (messages, now) -> List.of(ExtractedMemory.semantic("Jordan works at Initech.")));
      m.append(
          SELF, session, MemoryMessage.user("No, Jordan works at Initech.", T1.plusSeconds(30)));
      m.promote(SELF, session);
      var extracted =
          m.engine().records(JORDAN).stream()
              .filter(r -> r.content().equals("Jordan works at Initech."))
              .findFirst()
              .orElseThrow();
      // Recorded at extraction (the facade clock), after the retracting turn.
      assertThat(extracted.validity().recordedAt()).isAfter(T1.plusSeconds(30));
      var proposal = m.dream(SELF, JORDAN);
      assertThat(proposal.changes())
          .singleElement()
          .satisfies(
              c -> {
                assertThat(c.operation()).isEqualTo(Change.Operation.INVALIDATE);
                assertThat(c.target()).hasValue(extracted.id());
              });
    }
  }

  /**
   * The note takes its source's access, so a reviewer who may not write the source may not write
   * the note: acceptance refuses before writing anything, rather than applying the changes before
   * it and failing on the note.
   */
  @Test
  void aNoteTheReviewerMayNotWriteRefusesTheProposalBeforeAnythingIsWritten() {
    try (var m = memory(List.of("verification-backfill", "pattern-notes"))) {
      m.remember(SELF, record("tea", "Jordan drinks green tea.", T0));
      var plannerScope = JORDAN.withAgent("planner");
      m.remember(
          PLANNER,
          MemoryRecord.create(
                  "freeze",
                  plannerScope,
                  "semantic",
                  "The API freezes Thursday.",
                  Map.of("authority", "AGENT"),
                  T0)
              .withAccess(AccessPolicy.ownedBy("planner")));
      m.append(
          SessionOwner.of(JORDAN.withSession("u1")),
          JORDAN.withSession("u1"),
          MemoryMessage.user("Yes, Jordan drinks green tea.", T1));
      m.append(
          PLANNER,
          plannerScope.withSession("p1"),
          MemoryMessage.user("The API freezes Thursday.", T1));
      m.append(
          PLANNER,
          plannerScope.withSession("p2"),
          MemoryMessage.user("Again, The API freezes Thursday.", T1));
      var proposal = m.dream(SELF, JORDAN);
      assertThat(proposal.changes())
          .extracting(Change::operation)
          .containsExactly(Change.Operation.VERIFY, Change.Operation.ADD);
      var before = Generation.of(m.engine(), JORDAN).stateHash();
      assertThatThrownBy(() -> m.acceptProposal(SELF, JORDAN, proposal.id()))
          .isInstanceOf(ProposalReview.ProposalRefusedException.class)
          .hasMessageContaining("may not write");
      assertThat(Generation.of(m.engine(), JORDAN).stateHash()).isEqualTo(before);
    }
  }

  /** Dreaming's own keys are reserved: a write that is not dreaming's may not set them. */
  @Test
  void aUserWriteMayNotSetDreamingsReservedKeys() {
    try (var m = memory(List.of("pattern-notes"))) {
      assertThatThrownBy(
              () ->
                  m.remember(
                      SELF,
                      MemoryRecord.create(
                          "forged",
                          JORDAN,
                          "semantic",
                          "Recurs across 2 sessions (s1,s2) from src: x",
                          Map.of("authority", "AGENT", DreamStages.PATTERN_OF_KEY, "src"),
                          T0)))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining(DreamStages.PATTERN_OF_KEY);
      assertThat(m.engine().get(JORDAN, "forged")).isEmpty();
    }
  }
}
