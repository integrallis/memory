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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Review of #452 (D4-D6, pattern-note growth): the stages compose into proposals acceptance takes
 * whole, a pattern note never competes with its source, an old retraction never reaches a fact
 * re-asserted after it, and a note grows with its sessions instead of piling up. Through the
 * facade's real store and acceptance.
 */
class DreamCompositionTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final Principal SELF = Principal.user("jordan", "acme");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant T1 = T0.plusSeconds(3600);
  private static final Instant T2 = T0.plusSeconds(7200);

  /** The facade's clock, after every write and turn: acceptance closes records at this time. */
  private static final Clock CLOCK = Clock.fixed(T0.plusSeconds(86_400), ZoneOffset.UTC);

  private static final String[] TEXTS = {
    "Jordan works at Initech.",
    "Jordan drinks green tea.",
    "Jordan runs on Sundays.",
    "Jordan prefers window seats."
  };
  private static final String[] MARKERS = {"No, ", "Wrong: ", "Yes, ", "Correct, ", "Again, "};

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
    var all = new java.util.HashMap<>(meta);
    all.put("authority", "AGENT");
    m.remember(SELF, MemoryRecord.create(id, JORDAN, "semantic", text, all, at));
  }

  private static void say(Memory m, String session, String text, Instant at) {
    m.append(
        SessionOwner.of(JORDAN.withSession(session)),
        JORDAN.withSession(session),
        MemoryMessage.user(text, at));
  }

  @Test
  void twoTurnsRetractingOneFactAreOneInvalidation() {
    try (var m = memory(List.of("stale-invalidation"))) {
      remember(m, "stale", TEXTS[0], Map.of("topics", "work"), T0);
      say(m, "s1", "No, " + TEXTS[0], T1);
      say(m, "s2", "Wrong: " + TEXTS[0], T1);
      var p = m.dream(SELF, JORDAN);
      assertThat(p.changes())
          .singleElement()
          .satisfies(
              c -> {
                assertThat(c.operation()).isEqualTo(Change.Operation.INVALIDATE);
                assertThat(c.target()).hasValue("stale");
              });
      m.acceptProposal(SELF, JORDAN, p.id());
      assertThat(m.dream(SELF, JORDAN).changes()).isEmpty();
    }
  }

  @Test
  void aRetractionOfADuplicatePairInvalidatesBothAndMergesNeither() {
    try (var m = memory(DreamStages.NAMES)) {
      remember(m, "dup-1", TEXTS[0], Map.of("topics", "work"), T0);
      remember(m, "dup-2", TEXTS[0], Map.of("topics", "jobs"), T0.plusSeconds(1));
      say(m, "s1", "No, " + TEXTS[0], T1);
      var p = m.dream(SELF, JORDAN);
      assertThat(p.changes())
          .extracting(Change::operation, c -> c.target().orElse(""))
          .containsExactly(
              org.assertj.core.groups.Tuple.tuple(Change.Operation.INVALIDATE, "dup-1"),
              org.assertj.core.groups.Tuple.tuple(Change.Operation.INVALIDATE, "dup-2"));
      m.acceptProposal(SELF, JORDAN, p.id());
      assertThat(m.dream(SELF, JORDAN).changes()).isEmpty();
    }
  }

  @Test
  void aFactReassertedAfterItsRetractionIsNotInvalidatedByTheOldTurn() {
    try (var m = memory(List.of("stale-invalidation"))) {
      remember(m, "stale", TEXTS[0], Map.of("topics", "work"), T0);
      say(m, "s1", "No, " + TEXTS[0], T1);
      var first = m.dream(SELF, JORDAN);
      assertThat(first.changes()).hasSize(1);
      m.acceptProposal(SELF, JORDAN, first.id());
      remember(m, "again", TEXTS[0], Map.of("topics", "work-2026"), T2);
      assertThat(m.dream(SELF, JORDAN).changes()).isEmpty();
      assertThat(m.engine().get(JORDAN, "again").orElseThrow().validity().isOpenValidity())
          .isTrue();
    }
  }

  @Test
  void aPatternNoteOfAClaimCarriesNoClaimKeyAndLeavesItsSourceOpen() {
    try (var m = memory(List.of("pattern-notes"))) {
      remember(m, "src", TEXTS[2], Map.of("subject", "jordan", "predicate", "runs-on"), T0);
      say(m, "s1", TEXTS[2], T1);
      say(m, "s2", "Again, " + TEXTS[2], T1);
      var p = m.dream(SELF, JORDAN);
      var note = p.changes().getFirst().record().orElseThrow();
      assertThat(note.metadata()).doesNotContainKeys("subject", "predicate", "object");
      m.acceptProposal(SELF, JORDAN, p.id());
      assertThat(m.engine().get(JORDAN, "src").orElseThrow().validity().isOpenValidity()).isTrue();
      assertThat(m.engine().get(JORDAN, note.id()).orElseThrow().validity().isOpenValidity())
          .isTrue();
      assertThat(m.dream(SELF, JORDAN).changes()).isEmpty();
    }
  }

  /**
   * #266: a pattern note restates the memory it notes ("... from src: text"), citing it by {@link
   * DreamStages#PATTERN_OF_KEY}. Retracting that memory reaches the note through the derived-source
   * cascade like any other citation; before, the cascade read only {@code derivedFrom}, which on a
   * note names sessions, so the note stayed current and unmarked.
   */
  @Test
  void retractingTheNotedMemoryFlagsItsPatternNote() {
    try (var m = memory(List.of("pattern-notes"))) {
      m.engine().derivedSourcePolicy(com.integrallis.memory.api.model.DerivedSourcePolicy.FLAG);
      remember(m, "src", TEXTS[2], Map.of("topics", "sport"), T0);
      say(m, "s1", TEXTS[2], T1);
      say(m, "s2", "Again, " + TEXTS[2], T1);
      var p = m.dream(SELF, JORDAN);
      var note = p.changes().getFirst().record().orElseThrow();
      m.acceptProposal(SELF, JORDAN, p.id());

      assertThat(
              m.invalidate(
                  SELF,
                  JORDAN,
                  "src",
                  com.integrallis.memory.api.temporal.InvalidationReason.RETRACTED,
                  null))
          .isTrue();

      var after = m.engine().get(JORDAN, note.id()).orElseThrow();
      assertThat(after.metadata())
          .containsEntry(com.integrallis.memory.api.model.Derivation.STALE_SOURCE_KEY, "src");
    }
  }

  @Test
  void aNoteWhoseSessionsGrowIsSupersededByOneNamingThemAllRatherThanJoinedByAnother() {
    try (var m = memory(List.of("pattern-notes"))) {
      remember(m, "src", TEXTS[2], Map.of("topics", "sport"), T0);
      say(m, "s1", TEXTS[2], T1);
      say(m, "s2", "Again, " + TEXTS[2], T1);
      var first = m.dream(SELF, JORDAN);
      var older = first.changes().getFirst().record().orElseThrow().id();
      m.acceptProposal(SELF, JORDAN, first.id());

      say(m, "s3", "As always, " + TEXTS[2], T2);
      var grown = m.dream(SELF, JORDAN);
      assertThat(grown.changes())
          .singleElement()
          .satisfies(
              c -> {
                assertThat(c.operation()).isEqualTo(Change.Operation.SUPERSEDE);
                assertThat(c.target()).hasValue(older);
                assertThat(c.record().orElseThrow().content())
                    .isEqualTo("Recurs across 3 sessions (s1,s2,s3) from src: " + TEXTS[2]);
              });
      m.acceptProposal(SELF, JORDAN, grown.id());
      var openNotes =
          m.engine().records(JORDAN).stream()
              .filter(r -> "src".equals(r.metadata().get(DreamStages.PATTERN_OF_KEY)))
              .filter(r -> r.validity().isOpenValidity() && r.validity().isCurrentRecord())
              .toList();
      assertThat(openNotes).hasSize(1);
      assertThat(m.dream(SELF, JORDAN).changes()).isEmpty();
    }
  }

  @Test
  void aFactRetractedInTwoSessionsIsNotNotedAsRecurring() {
    try (var m = memory(List.of("pattern-notes"))) {
      remember(m, "src", TEXTS[0], Map.of("topics", "work"), T0);
      say(m, "s1", "No, " + TEXTS[0], T1);
      say(m, "s2", "Wrong: " + TEXTS[0], T1);
      assertThat(m.dream(SELF, JORDAN).changes()).isEmpty();
    }
  }

  // ------------------------------------------------------------------ randomized composition

  static Stream<Object[]> combinations() {
    var out = new ArrayList<Object[]>();
    var names = DreamStages.NAMES;
    for (var seed = 0L; seed < 12; seed++) {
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

  /**
   * Whatever stages run over whatever overlapping records and turns, acceptance takes the proposal
   * whole, and a second run over the same inputs proposes nothing.
   */
  @ParameterizedTest(name = "seed {0} {1}")
  @MethodSource("combinations")
  void everyProposalIsAcceptedWholeAndSettles(long seed, List<String> stages) {
    var random = new Random(seed);
    try (var m = memory(stages)) {
      var records = 2 + random.nextInt(5);
      for (var i = 0; i < records; i++) {
        remember(
            m,
            "r" + i,
            TEXTS[random.nextInt(TEXTS.length)],
            Map.of("topics", "t" + i),
            T0.plusSeconds(i));
      }
      for (var s = 1; s <= 3; s++) {
        var turns = random.nextInt(4);
        for (var t = 0; t < turns; t++) {
          say(
              m,
              "s" + s,
              MARKERS[random.nextInt(MARKERS.length)] + TEXTS[random.nextInt(TEXTS.length)],
              T1.plusSeconds(t));
        }
      }
      var first = m.dream(SELF, JORDAN);
      assertThatCode(() -> m.acceptProposal(SELF, JORDAN, first.id()))
          .as("accepting %s", first.changes())
          .doesNotThrowAnyException();
      var second = m.dream(SELF, JORDAN);
      assertThat(second.changes()).as("changes after acceptance").isEmpty();
    }
  }
}
