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
import com.integrallis.memory.core.dreaming.ProposedGeneration;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * The dreaming acceptance invariant (reviews of #452 and #467), over several rounds that interleave
 * writes and turns, with sessions growing across rounds, three owners (the user and two agents with
 * agent memories private), user metadata that looks like dreaming's own ({@code patternOf}, {@code
 * derivedFrom}), and a place name ending in a marker ("In Reno, ..."), for every one of the 15
 * combinations of stages. Every round:
 *
 * <ol>
 *   <li>the proposal is accepted whole;
 *   <li>a re-run over the same input is idle;
 *   <li>no change acts on a record from a session whose owner is not the record's owner;
 *   <li>no kept change cites a record another kept change closes.
 * </ol>
 *
 * The seeds are fixed. 12, 27, 32, 33 and 34 are the review of #467's failing seeds.
 */
class DreamInvariantTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final Principal SELF = Principal.user("jordan", "acme");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Clock CLOCK = Clock.fixed(T0.plusSeconds(86_400L * 30), ZoneOffset.UTC);
  private static final String[] TEXTS = {
    "Jordan works at Initech.",
    "Jordan drinks green tea.",
    "Jordan runs on Sundays.",
    "Jordan prefers window seats."
  };
  private static final String[] MARKERS = {
    "No, ", "Wrong: ", "Yes, ", "Correct, ", "Again, ", "", "In Reno, ", "Incorrect, "
  };
  private static final String[] OWNERS = {"", "planner", "coder"};
  private static final long[] SEEDS = {0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 12, 27, 32, 33, 34};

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

  static Stream<Object[]> cases() {
    var out = new ArrayList<Object[]>();
    var names = DreamStages.NAMES;
    for (var seed : SEEDS) {
      for (var mask = 1; mask < (1 << names.size()); mask++) {
        var chosen = new ArrayList<String>();
        for (var i = 0; i < names.size(); i++) {
          if ((mask & (1 << i)) != 0) {
            chosen.add(names.get(i));
          }
        }
        out.add(new Object[] {seed, List.copyOf(chosen)});
      }
    }
    return out.stream();
  }

  private static MemoryScope scopeOf(String owner) {
    return owner.isEmpty() ? JORDAN : JORDAN.withAgent(owner);
  }

  private static Principal principalOf(String owner) {
    return owner.isEmpty() ? SELF : Principal.agent(owner, "acme", "jordan");
  }

  @ParameterizedTest(name = "seed {0} {1}")
  @MethodSource("cases")
  void everyRoundIsAcceptedWholeSettlesAndStaysWithinItsOwner(long seed, List<String> stages) {
    var random = new Random(seed);
    try (var m = Memory.builder().embedder(EMBEDDER).clock(CLOCK).dreamStages(stages).build()) {
      m.secured().isolation(new IsolationPolicy(false, false, true, List.of()));
      var sessionOwner = new HashMap<String, String>();
      var t = T0;
      var id = 0;
      for (var round = 0; round < 4; round++) {
        var events = 2 + random.nextInt(7);
        for (var e = 0; e < events; e++) {
          t = t.plusSeconds(1 + random.nextInt(60));
          var owner = OWNERS[random.nextInt(OWNERS.length)];
          if (random.nextBoolean()) {
            var meta = new HashMap<String, String>();
            meta.put("authority", "AGENT");
            meta.put("topics", "t" + random.nextInt(3));
            if (random.nextInt(6) == 0 && id > 0) {
              // User metadata spelled like dreaming's: it must not make the record a note.
              meta.put("patternOf", "r" + random.nextInt(id));
              meta.put("derivedFrom", "s" + random.nextInt(3));
            }
            m.remember(
                principalOf(owner),
                MemoryRecord.create(
                    "r" + id++,
                    scopeOf(owner),
                    "semantic",
                    TEXTS[random.nextInt(TEXTS.length)],
                    meta,
                    t));
          } else {
            // Session ids are unique per segment, so each names its owner.
            var session = (owner.isEmpty() ? "user" : owner) + "-s" + random.nextInt(3);
            sessionOwner.put(session, owner);
            m.append(
                principalOf(owner),
                scopeOf(owner).withSession(session),
                MemoryMessage.user(
                    MARKERS[random.nextInt(MARKERS.length)] + TEXTS[random.nextInt(TEXTS.length)],
                    t));
          }
        }
        var proposal = m.dream(SELF, JORDAN);
        var label = "round " + round + " " + proposal.changes();
        withinOwners(m, proposal, sessionOwner, label);
        noKeptChangeCitesARecordAnotherCloses(proposal, label);
        assertThatCode(() -> m.acceptProposal(SELF, JORDAN, proposal.id()))
            .as("accepting %s", label)
            .doesNotThrowAnyException();
        assertThat(m.dream(SELF, JORDAN).changes()).as("re-run after %s", label).isEmpty();
      }
    }
  }

  /**
   * Invariant 3: a change resting on a session's turn acts only on that session owner's records.
   */
  private static void withinOwners(
      Memory m, ProposedGeneration proposal, Map<String, String> sessionOwner, String label) {
    for (var change : proposal.changes()) {
      var acted = new ArrayList<MemoryRecord>();
      change.target().flatMap(target -> m.engine().get(JORDAN, target)).ifPresent(acted::add);
      change.record().ifPresent(acted::add);
      for (var input : change.deliberation().inputs()) {
        if (input instanceof Citation.TranscriptSpan span) {
          var owner = sessionOwner.get(span.sessionId());
          for (var record : acted) {
            assertThat(record.scope().agentId().orElse(""))
                .as(
                    "%s acts on %s from %s's session %s; %s",
                    change.operation(), record.id(), owner, span.sessionId(), label)
                .isEqualTo(owner);
          }
        }
      }
    }
  }

  /** Invariant 4: no kept change cites a record another kept change closes. */
  private static void noKeptChangeCitesARecordAnotherCloses(
      ProposedGeneration proposal, String label) {
    var closing = new HashMap<String, Change>();
    for (var change : proposal.changes()) {
      if (change.operation() == Change.Operation.INVALIDATE
          || change.operation() == Change.Operation.SUPERSEDE) {
        closing.put(change.target().orElseThrow(), change);
      }
    }
    for (var change : proposal.changes()) {
      for (var input : change.deliberation().inputs()) {
        if (input instanceof Citation.RecordInput cited) {
          var closer = closing.get(cited.recordId());
          assertThat(closer == null || closer == change)
              .as("%s cites %s, which %s closes; %s", change, cited.recordId(), closer, label)
              .isTrue();
        }
      }
    }
  }
}
