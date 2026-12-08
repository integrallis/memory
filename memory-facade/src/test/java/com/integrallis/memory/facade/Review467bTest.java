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
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.AccessPolicy;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.security.Sensitivity;
import com.integrallis.memory.api.security.Visibility;
import com.integrallis.memory.core.dreaming.Change;
import com.integrallis.memory.core.dreaming.DreamStages;
import com.integrallis.memory.core.dreaming.Generation;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** Third adversarial pass on #467 (head 18490bbd). */
class Review467bTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final Principal SELF = Principal.user("jordan", "acme");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant T1 = T0.plusSeconds(3600);
  private static final Instant T2 = T0.plusSeconds(7200);
  private static final Clock CLOCK = Clock.fixed(T0.plusSeconds(86_400 * 30), ZoneOffset.UTC);
  private static final String X = "Jordan runs on Sundays.";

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

  private static void say(Memory m, MemoryScope session, String text, Instant at) {
    m.append(SessionOwner.of(session), session, MemoryMessage.user(text, at));
  }

  /**
   * The reserved dreaming.* namespace is waived for any write that states authority CONSOLIDATION
   * (SecuredMemoryStore.requireNoReservedKeys), and isNote trusts exactly that pair. A plain
   * remember that states CONSOLIDATION is admitted under the default write policy, so a user (or an
   * agent in its own scope) forges a note, and note growth then supersedes the forged record.
   */
  @Test
  void aRememberThatStatesConsolidationCannotPlantANoteThatDreamingThenCloses() {
    try (var m = memory(List.of("pattern-notes"))) {
      m.remember(
          SELF,
          MemoryRecord.create(
              "src", JORDAN, "semantic", X, Map.of("authority", "AGENT", "topics", "sport"), T0));
      var forged = new HashMap<String, String>();
      forged.put("authority", "CONSOLIDATION");
      forged.put(DreamStages.PATTERN_OF_KEY, "src");
      forged.put("derivedFrom", "s1");
      boolean admitted;
      try {
        m.remember(
            SELF,
            MemoryRecord.create(
                "mine",
                JORDAN,
                "semantic",
                "My own words about Sundays.",
                forged,
                T0.plusSeconds(1)));
        admitted = true;
      } catch (RuntimeException refused) {
        admitted = false;
      }
      say(m, JORDAN.withSession("s1"), X, T1);
      say(m, JORDAN.withSession("s2"), "Again, " + X, T1);
      var p = m.dream(SELF, JORDAN);
      if (!p.changes().isEmpty()) {
        m.acceptProposal(SELF, JORDAN, p.id());
      }
      if (admitted) {
        assertThat(m.engine().get(JORDAN, "mine").orElseThrow().validity().isOpenValidity())
            .as("forged note admitted by remember; proposal " + p.changes())
            .isTrue();
      }
    }
  }

  /**
   * statedAt reads derivedFrom as turn ids, and a turn's id falls back to its createdAt string
   * (MemoryMessage.turnId). derivedFrom is not reserved, so a record stated after a retraction can
   * name an earlier turn by its timestamp and be retracted by a turn that predates it.
   */
  @Test
  void aUserSetDerivedFromCannotMakeALaterStatementRetractedByAnEarlierTurn() {
    try (var m = memory(List.of("stale-invalidation"))) {
      var s1 = JORDAN.withSession("s1");
      say(m, s1, "Hello.", T0);
      say(m, s1, "No, " + X, T1);
      m.remember(
          SELF,
          MemoryRecord.create(
              "later",
              s1,
              "semantic",
              X,
              Map.of("authority", "HUMAN", "derivedFrom", T0.toString()),
              T2));
      var p = m.dream(SELF, JORDAN);
      assertThat(p.changes())
          .as("a statement recorded at T2 retracted by the T1 turn via derivedFrom=" + T0)
          .noneMatch(c -> c.operation() == Change.Operation.INVALIDATE);
    }
  }

  /**
   * Point 2: a reviewer that may not write a target is refused in preflight, before anything is
   * written, and the segment's state hash and the proposal survive. (Expected to pass.)
   */
  @Test
  void aRefusedAcceptanceWritesNothingAndKeepsTheProposal() {
    try (var m = memory(DreamStages.NAMES)) {
      m.remember(
          SELF,
          MemoryRecord.create(
                  "conf",
                  JORDAN,
                  "semantic",
                  "Jordan works at Initech.",
                  Map.of("authority", "HUMAN"),
                  T0)
              .withAccess(
                  new AccessPolicy(
                      Visibility.SEGMENT, Sensitivity.CONFIDENTIAL, Optional.empty(), List.of())));
      m.remember(
          SELF,
          MemoryRecord.create("src", JORDAN, "semantic", X, Map.of("authority", "AGENT"), T0));
      say(m, JORDAN.withSession("s1"), "No, Jordan works at Initech.", T1);
      say(m, JORDAN.withSession("s1"), X, T1.plusSeconds(1));
      say(m, JORDAN.withSession("s2"), "Again, " + X, T1);
      var planner = Principal.agent("planner", "acme", "jordan");
      var p = m.dream(planner, JORDAN);
      assertThat(p.changes()).isNotEmpty();
      var before = Generation.of(m.engine(), JORDAN).stateHash();
      assertThatThrownBy(() -> m.acceptProposal(planner, JORDAN, p.id()))
          .isInstanceOf(ProposalReview.ProposalRefusedException.class);
      assertThat(Generation.of(m.engine(), JORDAN).stateHash()).isEqualTo(before);
      assertThat(m.engine().get(JORDAN, "conf").orElseThrow().validity().isOpenValidity()).isTrue();
      m.acceptProposal(SELF, JORDAN, p.id());
    }
  }
}
