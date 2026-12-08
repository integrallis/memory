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
import com.integrallis.memory.api.security.IsolationPolicy;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.core.dreaming.Change;
import com.integrallis.memory.core.dreaming.Citation;
import com.integrallis.memory.core.dreaming.DreamStages;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/** Adversarial review of #467. */
class Review467Test {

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

  private static void remember(
      Memory m, String id, String text, Map<String, String> meta, Instant at) {
    var all = new HashMap<>(meta);
    all.put("authority", "AGENT");
    m.remember(SELF, MemoryRecord.create(id, JORDAN, "semantic", text, all, at));
  }

  private static void say(Memory m, String session, String text, Instant at) {
    m.append(
        SessionOwner.of(JORDAN.withSession(session)),
        JORDAN.withSession(session),
        MemoryMessage.user(text, at));
  }

  /**
   * Point 3: stale-invalidation reads every live session of the segment, whoever's it is, and
   * closes any agent's record. Under agent privacy a coder session's turn closes the planner's
   * private memory the coder cannot read.
   */
  @Test
  void anotherAgentsTurnDoesNotInvalidateThePlannersPrivateMemory() {
    try (var m = memory(List.of("stale-invalidation"))) {
      var planner = Principal.agent("planner", "acme", "jordan");
      var coder = Principal.agent("coder", "acme", "jordan");
      m.remember(
          planner,
          MemoryRecord.create(
              "p1",
              JORDAN.withAgent("planner"),
              "semantic",
              "The API freezes Thursday.",
              Map.of("authority", "AGENT"),
              T0));
      m.secured().isolation(new IsolationPolicy(false, false, true, List.of()));
      m.append(
          coder,
          JORDAN.withAgent("coder").withSession("c1"),
          MemoryMessage.user("No, The API freezes Thursday.", T1));
      var p = m.dream(SELF, JORDAN);
      if (!p.changes().isEmpty()) {
        m.acceptProposal(SELF, JORDAN, p.id());
      }
      assertThat(m.engine().get(JORDAN, "p1").orElseThrow().validity().isOpenValidity())
          .as("planner's private memory after coder's turn; proposal " + p.changes())
          .isTrue();
    }
  }

  /**
   * Point 4: the stage takes any open record carrying patternOf as the source's note, so a user
   * record that names its own patternOf and derivedFrom is superseded when sessions grow.
   */
  @Test
  void patternNoteGrowthDoesNotSupersedeAUserRecord() {
    try (var m = memory(List.of("pattern-notes"))) {
      remember(m, "src", X, Map.of("topics", "sport"), T0);
      remember(
          m,
          "mine",
          "My own note about Sunday runs.",
          Map.of("patternOf", "src", "derivedFrom", "s1"),
          T0.plusSeconds(1));
      say(m, "s1", X, T1);
      say(m, "s2", "Again, " + X, T1);
      var p = m.dream(SELF, JORDAN);
      if (!p.changes().isEmpty()) {
        m.acceptProposal(SELF, JORDAN, p.id());
      }
      assertThat(m.engine().get(JORDAN, "mine").orElseThrow().validity().isOpenValidity())
          .as("user's record after pattern-notes; proposal " + p.changes())
          .isTrue();
    }
  }

  /**
   * Point 2: coherent() drops an ADD that cites a record another stage closes, but not a SUPERSEDE:
   * a grown pattern note citing a source stale-invalidation retracts in the same proposal is kept,
   * and acceptance writes a fresh note about a retracted record.
   */
  @Test
  void noKeptChangeCitesARecordAnotherStageOfTheSameProposalCloses() {
    try (var m = memory(DreamStages.NAMES)) {
      remember(m, "src", X, Map.of("topics", "sport"), T0);
      say(m, "s1", X, T1);
      say(m, "s2", "Again, " + X, T1);
      m.acceptProposal(SELF, JORDAN, m.dream(SELF, JORDAN).id());
      say(m, "s3", "As always, " + X, T2);
      say(m, "s4", "No, " + X, T2);
      var p = m.dream(SELF, JORDAN);
      var closedBy = new HashMap<String, String>();
      for (var c : p.changes()) {
        if (c.operation() == Change.Operation.INVALIDATE
            || c.operation() == Change.Operation.SUPERSEDE) {
          closedBy.put(c.target().orElseThrow(), c.deliberation().stage());
        }
      }
      for (var c : p.changes()) {
        for (var in : c.deliberation().inputs()) {
          if (in instanceof Citation.RecordInput r
              && closedBy.containsKey(r.recordId())
              && !closedBy.get(r.recordId()).equals(c.deliberation().stage())
              && !c.target().map(r.recordId()::equals).orElse(false)) {
            throw new AssertionError(
                c
                    + " cites "
                    + r.recordId()
                    + " closed by "
                    + closedBy.get(r.recordId())
                    + "; all: "
                    + p.changes());
          }
        }
      }
    }
  }

  /**
   * Points 1/2, minimal form of seeds 12/32/33: the earliest of three duplicates is retracted, the
   * two later ones were stated after the turn. coherent() drops both merges (their survivor is
   * invalidated) without electing the next survivor, so the re-run after acceptance proposes a
   * merge: the re-run invariant fails. Seeds 27/34 are the same cause one step on: both later
   * duplicates get a pattern note, the notes have identical text, and the re-run merges them.
   */
  @Test
  void retractingTheSurvivorOfThreeDuplicatesStillSettlesInOneAcceptance() {
    try (var m = memory(DreamStages.NAMES)) {
      remember(m, "d1", TEXTS[0], Map.of("topics", "a"), T0);
      say(m, "s1", "No, " + TEXTS[0], T1);
      remember(m, "d2", TEXTS[0], Map.of("topics", "b"), T2);
      remember(m, "d3", TEXTS[0], Map.of("topics", "c"), T2.plusSeconds(1));
      var p = m.dream(SELF, JORDAN);
      m.acceptProposal(SELF, JORDAN, p.id());
      assertThat(m.dream(SELF, JORDAN).changes())
          .as("re-run after accepting " + p.changes())
          .isEmpty();
    }
  }

  /**
   * Point 5: DreamStages.retracts matches a marker as a string suffix with no word boundary, so "In
   * Reno, X" reads as a retraction ("reno," ends with "no,"). Older than #467 for
   * stale-invalidation; #467 shares it into pattern-notes, where the same turn no longer counts as
   * a recurrence.
   */
  @Test
  void aPlaceNameEndingInNoIsNotARetraction() {
    try (var m = memory(List.of("stale-invalidation"))) {
      remember(m, "src", X, Map.of("topics", "sport"), T0);
      say(m, "s1", "In Reno, " + X, T1);
      assertThat(m.dream(SELF, JORDAN).changes()).isEmpty();
    }
  }

  static Stream<Long> seeds() {
    return Stream.iterate(0L, s -> s + 1).limit(60);
  }

  private static final String[] TEXTS = {
    "Jordan works at Initech.", "Jordan drinks green tea.", X, "Jordan prefers window seats."
  };
  private static final String[] MARKERS = {"No, ", "Wrong: ", "Yes, ", "Correct, ", "Again, ", ""};

  /**
   * Point 1/2: the PR's invariant over several rounds, records interleaved with turns, sessions
   * growing across rounds, claim keys on some records. Each acceptance must succeed whole and a
   * re-run with no new input must be idle.
   */
  @ParameterizedTest(name = "seed {0}")
  @MethodSource("seeds")
  void multiRoundInterleavedCompositionAcceptsWholeAndSettles(long seed) {
    var random = new Random(seed);
    try (var m = memory(DreamStages.NAMES)) {
      var t = T0;
      var id = 0;
      for (var round = 0; round < 4; round++) {
        var events = 2 + random.nextInt(6);
        for (var e = 0; e < events; e++) {
          t = t.plusSeconds(1 + random.nextInt(60));
          if (random.nextBoolean()) {
            var meta = new HashMap<String, String>();
            meta.put("topics", "t" + random.nextInt(3));
            remember(m, "r" + id++, TEXTS[random.nextInt(TEXTS.length)], meta, t);
          } else {
            say(
                m,
                "s" + random.nextInt(5),
                MARKERS[random.nextInt(MARKERS.length)] + TEXTS[random.nextInt(TEXTS.length)],
                t);
          }
        }
        var p = m.dream(SELF, JORDAN);
        var applied = new ArrayList<Object>();
        assertThatCode(() -> applied.addAll(m.acceptProposal(SELF, JORDAN, p.id()).applied()))
            .as("round %d accepting %s", round, p.changes())
            .doesNotThrowAnyException();
        var again = m.dream(SELF, JORDAN);
        var state = new ArrayList<String>();
        m.engine()
            .records(JORDAN)
            .forEach(
                r ->
                    state.add(
                        r.id()
                            + "["
                            + r.validity().validFrom()
                            + ".."
                            + (r.validity().isOpenValidity() ? "open" : "closed")
                            + " rec="
                            + r.validity().recordedAt()
                            + "] "
                            + r.content()));
        assertThat(again.changes())
            .as("round %d re-run; previous applied %s; records %s", round, applied, state)
            .isEmpty();
      }
    }
  }
}
