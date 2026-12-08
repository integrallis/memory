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
import static org.assertj.core.api.Assertions.assertThatCode;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.core.dreaming.Change;
import com.integrallis.memory.core.dreaming.DreamStages;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Review of #452: stage outputs that acceptance cannot take, and re-runs after user writes. */
class ReviewDreamStagesTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final Principal SELF = Principal.user("jordan", "acme");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");

  /**
   * When the turns are said: after the records they speak of. Re-timed after the review of #467:
   * stale-invalidation reaches only what was recorded before a turn, so turns at T0 made the
   * retraction tests pass without the stage firing.
   */
  private static final Instant TURN = T0.plusSeconds(60);

  /** A user write after the turns. */
  private static final Instant LATER = T0.plusSeconds(120);

  private static final Clock CLOCK = Clock.fixed(T0, ZoneOffset.UTC);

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

  private static void remember(Memory m, String id, String text, String topic) {
    m.remember(
        SELF,
        MemoryRecord.create(
            id, JORDAN, "semantic", text, Map.of("authority", "AGENT", "topics", topic), T0));
  }

  /** Two sessions each retract the same fact: the stage proposes two INVALIDATEs of one target. */
  @Test
  void staleInvalidationAloneProducesAnAcceptableProposalWhenTwoTurnsRetractOneFact() {
    try (var m = memory(List.of("stale-invalidation"))) {
      remember(m, "stale", "Jordan works at Initech.", "work");
      m.append(
          SessionOwner.of(JORDAN.withSession("s1")),
          JORDAN.withSession("s1"),
          MemoryMessage.user("No, Jordan works at Initech.", TURN));
      m.append(
          SessionOwner.of(JORDAN.withSession("s2")),
          JORDAN.withSession("s2"),
          MemoryMessage.user("Wrong: Jordan works at Initech.", TURN));
      var p = m.dream(SELF, JORDAN);
      assertThat(p.changes()).as("the stage fires").isNotEmpty();
      assertThatCode(() -> m.acceptProposal(SELF, JORDAN, p.id())).doesNotThrowAnyException();
    }
  }

  /** duplicate-merge and stale-invalidation over the same duplicate pair. */
  @Test
  void allStagesTogetherProduceAnAcceptableProposalOverOverlappingRecords() {
    try (var m = memory(DreamStages.NAMES)) {
      remember(m, "dup-1", "Jordan works at Initech.", "work");
      remember(m, "dup-2", "Jordan works at Initech.", "jobs");
      m.append(
          SessionOwner.of(JORDAN.withSession("s1")),
          JORDAN.withSession("s1"),
          MemoryMessage.user("No, Jordan works at Initech.", TURN));
      var p = m.dream(SELF, JORDAN);
      assertThat(p.changes()).isNotEmpty();
      assertThatCode(() -> m.acceptProposal(SELF, JORDAN, p.id())).doesNotThrowAnyException();
    }
  }

  /**
   * A fact retracted, accepted, then re-asserted by the user: the old retraction turn must not keep
   * invalidating the new assertion on every run.
   */
  @Test
  void aReassertedFactIsNotInvalidatedAgainByTheOldRetraction() {
    try (var m = memory(List.of("stale-invalidation"))) {
      remember(m, "stale", "Jordan works at Initech.", "work");
      m.append(
          SessionOwner.of(JORDAN.withSession("s1")),
          JORDAN.withSession("s1"),
          MemoryMessage.user("No, Jordan works at Initech.", TURN));
      var first = m.dream(SELF, JORDAN);
      assertThat(first.changes()).as("the retraction fires").isNotEmpty();
      m.acceptProposal(SELF, JORDAN, first.id());
      m.remember(
          SELF,
          MemoryRecord.create(
              "again",
              JORDAN,
              "semantic",
              "Jordan works at Initech.",
              Map.of("authority", "AGENT", "topics", "work-2026"),
              LATER));
      var second = m.dream(SELF, JORDAN);
      assertThat(second.changes())
          .as("changes after the user re-asserted the fact")
          .noneMatch(c -> c.operation() == Change.Operation.INVALIDATE);
    }
  }

  /**
   * pattern-notes copies the source's metadata into the note (DreamStages.PatternNoteStage), the
   * claim key (subject, predicate) included, so admitting the note can be judged a contradiction of
   * its own source and close it.
   */
  @Test
  void acceptingAPatternNoteLeavesItsSourceOpen() {
    try (var m = memory(List.of("pattern-notes"))) {
      m.remember(
          SELF,
          MemoryRecord.create(
              "src",
              JORDAN,
              "semantic",
              "Jordan runs on Sundays.",
              Map.of("authority", "AGENT", "subject", "jordan", "predicate", "runs_on"),
              T0));
      m.append(
          SessionOwner.of(JORDAN.withSession("s1")),
          JORDAN.withSession("s1"),
          MemoryMessage.user("Jordan runs on Sundays.", T0));
      m.append(
          SessionOwner.of(JORDAN.withSession("s2")),
          JORDAN.withSession("s2"),
          MemoryMessage.user("Again, Jordan runs on Sundays.", T0));
      var p = m.dream(SELF, JORDAN);
      assertThat(p.changes()).isNotEmpty();
      var acceptance = m.acceptProposal(SELF, JORDAN, p.id());
      assertThat(m.engine().get(JORDAN, "src").orElseThrow().validity().isOpenValidity())
          .as("source after accepting its pattern note: " + acceptance.applied())
          .isTrue();
    }
  }
}
