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

import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.extraction.ExtractedMemory;
import com.integrallis.memory.api.extraction.ExtractionAttribution;
import com.integrallis.memory.api.extraction.ExtractionPolicy;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.inference.FactExtractor;
import com.integrallis.memory.api.inference.Summarizer;
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.core.consolidation.Consolidation;
import com.integrallis.memory.core.graph.ClaimTrunk;
import com.integrallis.memory.core.graph.TrunkStrategy;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * #269 review of #672, through the facade: under speaker-precedence a user's correction closes the
 * held assistant claim beside the incumbent it supersedes, and what was derived from that held
 * claim is handled exactly as what was derived from the incumbent: a claim trunk is re-derived
 * (#267) and a consolidation tier's summary drops it (#276). The tier is wired as memory-server
 * wires it, through the facade's governor, with a verbatim summariser.
 */
class SpeakerPrecedenceReachesDerivedTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final Principal SELF = Principal.user("jordan", "acme");
  private static final Principal TIER = Principal.agent("consolidation", "acme", "jordan");
  private static final Instant NOW = Instant.parse("2026-04-02T00:00:00Z");

  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var vector = new float[256];
          for (var word : text.toLowerCase(Locale.ROOT).split("[^a-z0-9]+")) {
            if (!word.isEmpty()) {
              vector[Math.floorMod(word.hashCode(), 256)] += 1;
            }
          }
          return vector;
        }

        @Override
        public int dimension() {
          return 256;
        }
      };

  private static final Summarizer VERBATIM = (texts, instruction) -> String.join("\n", texts);

  /** A clock each step moves on by a minute, so later statements are later in valid time too. */
  private static final class Ticking extends Clock {
    private final AtomicReference<Instant> now = new AtomicReference<>(NOW);

    @Override
    public java.time.ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(java.time.ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return now.get();
    }

    Instant tick() {
      return now.updateAndGet(t -> t.plusSeconds(60));
    }
  }

  private final Ticking clock = new Ticking();
  private final AtomicReference<Consolidation> tier = new AtomicReference<>();
  private final List<com.integrallis.memory.api.admission.AdmissionDecision> decisions =
      new java.util.concurrent.CopyOnWriteArrayList<>();

  private final Memory memory =
      Memory.builder()
          .embedder(EMBEDDER)
          .clock(clock)
          .admission(
              AdmissionSettings.defaults()
                  .withExtractionPolicy(
                      ExtractionPolicy.defaults()
                          .withAttribution(ExtractionAttribution.SPEAKER_PRECEDENCE)))
          .governor(
              decision -> {
                decisions.add(decision);
                var consolidation = tier.get();
                if (consolidation != null
                    && !decision.candidate().typeId().startsWith("summary.")
                    && !ClaimTrunk.TRUNK_TYPE.equals(decision.candidate().typeId())) {
                  consolidation.onAdmission(decision, clock.instant());
                }
              })
          .build();

  @AfterEach
  void tearDown() {
    memory.close();
  }

  private static String text(String spouse) {
    return "igor-of-kiev spouse " + spouse + ".";
  }

  /** One session in which {@code role} states Igor's spouse, extracted as one claim, promoted. */
  private void said(MemoryMessage.Role role, String spouse) {
    said(role, "spouse", spouse);
  }

  /** One session in which {@code role} states {@code predicate} of Igor, promoted. */
  private void said(MemoryMessage.Role role, String predicate, String value) {
    var sentence = "igor-of-kiev " + predicate + " " + value + ".";
    var session = JORDAN.withSession("s-" + UUID.randomUUID());
    var turn = MemoryMessage.of(role, sentence, clock.tick());
    memory.append(SELF, session, turn);
    memory.extract(
        SELF,
        session,
        (messages, now) ->
            List.of(
                new ExtractedMemory(
                    "semantic",
                    sentence,
                    List.of(),
                    List.of(),
                    Optional.empty(),
                    List.of(turn.turnId()),
                    Optional.of(
                        FactExtractor.Fact.single("igor-of-kiev", predicate, value, sentence)))));
    clock.tick();
    memory.promote(SELF, session);
  }

  private static boolean current(MemoryRecord record) {
    return record.validity().isOpenValidity() && record.validity().isCurrentRecord();
  }

  private boolean holds(String spouse) {
    return memory.engine().records(JORDAN).stream()
        .anyMatch(r -> r.content().equals(text(spouse)) && current(r));
  }

  private List<String> currentOfType(java.util.function.Predicate<String> type) {
    return memory.engine().records(JORDAN).stream()
        .filter(r -> type.test(r.typeId()))
        .filter(SpeakerPrecedenceReachesDerivedTest::current)
        .map(MemoryRecord::content)
        .toList();
  }

  @Test
  void aTrunkCitingTheHeldAssistantClaimIsRederivedWhenTheUsersCorrectionClosesIt() {
    said(MemoryMessage.Role.USER, "Olga of Kiev");
    said(MemoryMessage.Role.ASSISTANT, "Nadia of Kiev");
    assertThat(holds("Olga of Kiev")).isTrue();
    assertThat(holds("Nadia of Kiev")).as("held beside the user's claim").isTrue();
    memory.rebuildTrunks(SELF, JORDAN, TrunkStrategy.fixed(3), 3, 40, clock.tick());
    assertThat(currentOfType(ClaimTrunk.TRUNK_TYPE::equals))
        .anyMatch(trunk -> trunk.contains("Nadia of Kiev [current]"));

    said(MemoryMessage.Role.USER, "Zoya of Kiev");

    assertThat(holds("Olga of Kiev")).isFalse();
    assertThat(holds("Nadia of Kiev")).isFalse();
    assertThat(currentOfType(ClaimTrunk.TRUNK_TYPE::equals))
        .noneMatch(trunk -> trunk.contains("Olga of Kiev [current]"))
        .noneMatch(trunk -> trunk.contains("Nadia of Kiev [current]"))
        .anyMatch(trunk -> trunk.contains("Zoya of Kiev [current]"));
  }

  @Test
  void aSummaryCondensingTheUsersEarlierClaimDropsItWhenTheCorrectionClosesItBesideTheHeldClaim() {
    var consolidation = memory.consolidation(TIER, JORDAN, VERBATIM, 2, 2);
    tier.set(consolidation);
    said(MemoryMessage.Role.USER, "Olga of Kiev");
    said(MemoryMessage.Role.ASSISTANT, "Nadia of Kiev");
    consolidation.flush(clock.tick());
    // A held claim is not offered to the tier, as an under-trusted one is not: the summary holds
    // the user's claim, which the correction then closes beside the incumbent it picks.
    assertThat(currentOfType(type -> type.startsWith("summary.")))
        .anyMatch(summary -> summary.contains("Olga of Kiev"))
        .noneMatch(summary -> summary.contains("Nadia of Kiev"));

    said(MemoryMessage.Role.USER, "Zoya of Kiev");
    consolidation.flush(clock.tick());

    assertThat(currentOfType(type -> type.startsWith("summary.")))
        .noneMatch(summary -> summary.contains("Olga of Kiev"))
        .noneMatch(summary -> summary.contains("Nadia of Kiev"));
  }

  /**
   * A correction stated under another name for the same relation (#54's vocabulary): admission
   * widens the key to the stored claims' name, so the readings it closes are not on the
   * correction's own key, and only the decision's {@code closedIds()} names the one closed beside
   * the incumbent. The trunk built while both stood narrates neither as current afterwards.
   */
  @Test
  void aTrunkCitingAReadingClosedBesideTheIncumbentUnderAWidenedKeyIsRederived() {
    memory
        .engine()
        .predicateEquivalence(
            com.integrallis.memory.api.inference.PredicateEquivalence.fromVocabulary(
                com.integrallis.memory.api.inference.PredicateVocabulary.of(
                    java.util.Map.of(
                        "location",
                        com.integrallis.memory.api.inference.PredicateVocabulary.Term.of(
                            "location"),
                        "located-in",
                        com.integrallis.memory.api.inference.PredicateVocabulary.Term.of(
                            "location")))));
    said(MemoryMessage.Role.USER, "located-in", "Kiev");
    said(MemoryMessage.Role.ASSISTANT, "located-in", "Lviv");
    memory.rebuildTrunks(SELF, JORDAN, TrunkStrategy.fixed(3), 3, 40, clock.tick());
    assertThat(currentOfType(ClaimTrunk.TRUNK_TYPE::equals))
        .anyMatch(trunk -> trunk.contains("Kiev [current]"))
        .anyMatch(trunk -> trunk.contains("Lviv [current]"));

    said(MemoryMessage.Role.USER, "location", "Odesa");

    assertThat(currentOfType(ClaimTrunk.TRUNK_TYPE::equals))
        .noneMatch(trunk -> trunk.contains("Kiev [current]"))
        .noneMatch(trunk -> trunk.contains("Lviv [current]"));
  }

  /**
   * #704 (M17): a trunk that cites only a reading closed beside the incumbent, never the incumbent,
   * is re-derived too. The trunk is built while the user's first claim stands alone; the
   * assistant's claim is then held beside it and becomes the incumbent the correction picks (equal
   * trust, later valid time), so the trunk's one claim is the extra closed reading. Under a widened
   * key that reading is not on the correction's own key either, so only the decision's {@code
   * closedIds()} reaches it.
   */
  @Test
  void aTrunkCitingOnlyTheReadingClosedBesideTheIncumbentIsRederived() {
    memory
        .engine()
        .predicateEquivalence(
            com.integrallis.memory.api.inference.PredicateEquivalence.fromVocabulary(
                com.integrallis.memory.api.inference.PredicateVocabulary.of(
                    java.util.Map.of(
                        "location",
                        com.integrallis.memory.api.inference.PredicateVocabulary.Term.of(
                            "location"),
                        "located-in",
                        com.integrallis.memory.api.inference.PredicateVocabulary.Term.of(
                            "location")))));
    said(MemoryMessage.Role.USER, "located-in", "Kiev");
    memory.rebuildTrunks(SELF, JORDAN, TrunkStrategy.fixed(3), 3, 40, clock.tick());
    said(MemoryMessage.Role.ASSISTANT, "located-in", "Lviv");
    assertThat(currentOfType(ClaimTrunk.TRUNK_TYPE::equals))
        .as("the trunk cites the user's claim and not the assistant's")
        .singleElement()
        .satisfies(trunk -> assertThat(trunk).contains("Kiev [current]").doesNotContain("Lviv"));
    var kiev = idOf("igor-of-kiev located-in Kiev.");
    var lviv = idOf("igor-of-kiev located-in Lviv.");

    decisions.clear();
    said(MemoryMessage.Role.USER, "location", "Odesa");

    assertThat(decisions)
        .filteredOn(
            com.integrallis.memory.api.admission.AdmissionDecision.Contradicts.class::isInstance)
        .map(com.integrallis.memory.api.admission.AdmissionDecision.Contradicts.class::cast)
        .as("the incumbent is the assistant's claim; the user's is closed beside it")
        .singleElement()
        .satisfies(
            c -> {
              assertThat(c.invalidatedId()).isEqualTo(lviv);
              assertThat(c.alsoClosed()).containsExactly(kiev);
            });
    assertThat(currentOfType(ClaimTrunk.TRUNK_TYPE::equals))
        .noneMatch(trunk -> trunk.contains("Kiev [current]"))
        .noneMatch(trunk -> trunk.contains("Lviv [current]"));
  }

  private String idOf(String content) {
    return memory.engine().records(JORDAN).stream()
        .filter(r -> r.content().equals(content))
        .map(MemoryRecord::id)
        .findFirst()
        .orElseThrow();
  }
}
