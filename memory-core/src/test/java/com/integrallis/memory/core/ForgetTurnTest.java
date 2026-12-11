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
package com.integrallis.memory.core;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.MemoryGovernor;
import com.integrallis.memory.api.extraction.ExtractedMemory;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.Derivation;
import com.integrallis.memory.api.model.DerivedSourcePolicy;
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.api.temporal.InvalidationReason;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * #278: a fact extracted on the session path names the turn it came from, and forgetting that turn
 * reaches the fact through the derived-source cascade (#267), read from the engine's own {@code
 * wm.sourceTurns} (never from {@code derivedFrom}, which a caller may state).
 */
class ForgetTurnTest {

  private static final MemoryScope SESSION = MemoryScope.of("acme", "jordan").withSession("s-1");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant T1 = Instant.parse("2026-03-01T00:01:00Z");
  private static final Instant T2 = Instant.parse("2026-03-01T00:02:00Z");

  /** One direction per distinct text, so recall cannot confuse two facts. */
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

  private final MemoryStore longTerm =
      new MemoryStore(
          new InMemoryDocumentStore(),
          new BruteForceVectorIndex(16),
          null,
          RetrievalSettings.defaults().semanticOnly());
  private final WorkingMemorySessions sessions =
      new WorkingMemorySessions(new InMemoryDocumentStore(), longTerm);

  @AfterEach
  void tearDown() {
    longTerm.close();
  }

  private String turnId(int index) {
    return sessions.get(SESSION, T2).orElseThrow().messages().get(index).turnId();
  }

  /** Forgets a turn as the agent the scope names, the way the facade passes a caller's agent. */
  private WorkingMemorySessions.TurnForgotten forget(MemoryScope scope, String turnId, Instant at) {
    return sessions.forgetTurn(scope, turnId, scope.agentId(), at);
  }

  private void promote() {
    sessions.promote(
        SESSION,
        EMBEDDER,
        AdmissionSettings.defaults(),
        MemoryGovernor.none(),
        T1,
        true,
        com.integrallis.memory.api.provenance.WriteAuthority.AGENT,
        com.integrallis.memory.api.provenance.Trust.REPORTED,
        MemoryStore.CandidateAccess.system("test: writes the engine directly"),
        java.util.Map.of());
  }

  private MemoryRecord fact(String content) {
    return longTerm.records(SESSION).stream()
        .filter(r -> r.content().equals(content))
        .findFirst()
        .orElseThrow();
  }

  private boolean current(String content) {
    return fact(content).validity().isValidAt(T2);
  }

  /** Two turns, extracted turn by turn (the session path's own extractor), promoted. */
  private void twoTurnsExtractedAndPromoted() {
    sessions.append(
        SESSION,
        MemoryMessage.user("I moved to Lisbon.", T0),
        T0,
        com.integrallis.memory.api.provenance.Trust.REPORTED);
    sessions.append(
        SESSION,
        MemoryMessage.user("I bought a red bike.", T0.plusSeconds(1)),
        T0,
        com.integrallis.memory.api.provenance.Trust.REPORTED);
    sessions.extractAndStage(SESSION, new TurnExtractor(), T1);
    promote();
  }

  @Test
  void theSessionPathsExtractorNamesEachFactsOwnTurn() {
    twoTurnsExtractedAndPromoted();

    var lisbon = fact("user: I moved to Lisbon.");
    var bike = fact("user: I bought a red bike.");
    assertThat(lisbon.metadata())
        .containsEntry(WorkingMemorySessions.SOURCE_TURNS, turnId(0))
        .containsEntry(Derivation.DERIVED_FROM_KEY, turnId(0));
    assertThat(bike.metadata())
        .containsEntry(WorkingMemorySessions.SOURCE_TURNS, turnId(1))
        .containsEntry(Derivation.DERIVED_FROM_KEY, turnId(1));
  }

  @Test
  void anExtractorThatNamesNoSourceStillGetsEveryOfferedTurn() {
    sessions.append(
        SESSION,
        MemoryMessage.user("I moved to Lisbon.", T0),
        T0,
        com.integrallis.memory.api.provenance.Trust.REPORTED);
    sessions.append(
        SESSION,
        MemoryMessage.user("I bought a red bike.", T0.plusSeconds(1)),
        T0,
        com.integrallis.memory.api.provenance.Trust.REPORTED);
    sessions.extractAndStage(
        SESSION,
        (messages, now) -> List.of(ExtractedMemory.semantic("Jordan lives in Lisbon.")),
        T1);
    promote();

    assertThat(fact("Jordan lives in Lisbon.").metadata())
        .containsEntry(WorkingMemorySessions.SOURCE_TURNS, turnId(0) + "," + turnId(1));
  }

  @Test
  void aSourceTurnTheExtractorWasNotOfferedIsIgnored() {
    sessions.append(
        SESSION,
        MemoryMessage.user("I moved to Lisbon.", T0),
        T0,
        com.integrallis.memory.api.provenance.Trust.REPORTED);
    sessions.extractAndStage(
        SESSION,
        (messages, now) ->
            List.of(
                new ExtractedMemory(
                    "semantic",
                    "Jordan lives in Lisbon.",
                    List.of(),
                    List.of(),
                    Optional.empty(),
                    List.of("not-a-turn-of-this-pass"))),
        T1);
    promote();

    assertThat(fact("Jordan lives in Lisbon.").metadata())
        .containsEntry(WorkingMemorySessions.SOURCE_TURNS, turnId(0));
  }

  @Test
  void forgettingATurnRetiresTheFactDerivedOnlyFromItUnderRetireExclusive() {
    longTerm.derivedSourcePolicy(DerivedSourcePolicy.RETIRE_EXCLUSIVE);
    twoTurnsExtractedAndPromoted();
    var forgotten = turnId(0);

    var result = forget(SESSION, forgotten, T2);

    assertThat(result.found()).isTrue();
    assertThat(result.retired()).containsExactly(fact("user: I moved to Lisbon.").id());
    assertThat(current("user: I moved to Lisbon.")).isFalse();
    assertThat(fact("user: I moved to Lisbon.").validity().invalidations())
        .extracting(c -> c.reason())
        .containsExactly(InvalidationReason.SOURCE_RETIRED);
    assertThat(current("user: I bought a red bike.")).isTrue();
    assertThat(sessions.get(SESSION, T2).orElseThrow().messages())
        .extracting(MemoryMessage::content)
        .containsExactly("I bought a red bike.");
  }

  @Test
  void forgettingATurnFlagsTheFactUnderFlag() {
    longTerm.derivedSourcePolicy(DerivedSourcePolicy.FLAG);
    twoTurnsExtractedAndPromoted();
    var forgotten = turnId(0);

    var result = forget(SESSION, forgotten, T2);

    assertThat(result.flagged()).containsExactly(fact("user: I moved to Lisbon.").id());
    assertThat(current("user: I moved to Lisbon.")).isTrue();
    assertThat(fact("user: I moved to Lisbon.").metadata())
        .containsEntry(Derivation.STALE_SOURCE_KEY, forgotten);
  }

  @Test
  void underOffTheTurnIsForgottenAndTheFactIsReportedUntouched() {
    longTerm.derivedSourcePolicy(DerivedSourcePolicy.OFF);
    twoTurnsExtractedAndPromoted();

    var result = forget(SESSION, turnId(0), T2);

    assertThat(result.found()).isTrue();
    assertThat(result.untouched()).containsExactly(fact("user: I moved to Lisbon.").id());
    assertThat(current("user: I moved to Lisbon.")).isTrue();
  }

  /** A fact that names two turns is retired only when neither is left (TencentDB's split). */
  @Test
  void aFactFromTwoTurnsIsFlaggedUntilBothAreForgotten() {
    longTerm.derivedSourcePolicy(DerivedSourcePolicy.RETIRE_EXCLUSIVE);
    sessions.append(
        SESSION,
        MemoryMessage.user("I moved to Lisbon.", T0),
        T0,
        com.integrallis.memory.api.provenance.Trust.REPORTED);
    sessions.append(
        SESSION,
        MemoryMessage.user("Lisbon is home now.", T0.plusSeconds(1)),
        T0,
        com.integrallis.memory.api.provenance.Trust.REPORTED);
    sessions.extractAndStage(
        SESSION,
        (messages, now) -> List.of(ExtractedMemory.semantic("Jordan lives in Lisbon.")),
        T1);
    promote();
    var first = turnId(0);
    var second = turnId(1);

    var once = forget(SESSION, first, T2);
    assertThat(once.flagged()).containsExactly(fact("Jordan lives in Lisbon.").id());
    assertThat(current("Jordan lives in Lisbon.")).isTrue();

    var twice = forget(SESSION, second, T2.plusSeconds(1));
    assertThat(twice.retired()).containsExactly(fact("Jordan lives in Lisbon.").id());
    assertThat(fact("Jordan lives in Lisbon.").validity().isValidAt(T2.plusSeconds(2))).isFalse();
  }

  /** A staged memory extracted from the turn, not yet promoted, leaves with it. */
  @Test
  void aStagedMemoryFromTheTurnIsDropped() {
    sessions.append(
        SESSION,
        MemoryMessage.user("I moved to Lisbon.", T0),
        T0,
        com.integrallis.memory.api.provenance.Trust.REPORTED);
    sessions.append(
        SESSION,
        MemoryMessage.user("I bought a red bike.", T0.plusSeconds(1)),
        T0,
        com.integrallis.memory.api.provenance.Trust.REPORTED);
    sessions.extractAndStage(SESSION, new TurnExtractor(), T1);

    var result = forget(SESSION, turnId(0), T2);

    assertThat(result.stagedDropped()).isEqualTo(1);
    assertThat(sessions.get(SESSION, T2).orElseThrow().staged())
        .extracting(MemoryRecord::content)
        .containsExactly("user: I bought a red bike.");
  }

  @Test
  void aTurnTheSessionDoesNotHoldIsNotFound() {
    sessions.append(
        SESSION,
        MemoryMessage.user("I moved to Lisbon.", T0),
        T0,
        com.integrallis.memory.api.provenance.Trust.REPORTED);

    var result = forget(SESSION, "no-such-turn", T2);

    assertThat(result.found()).isFalse();
    assertThat(sessions.get(SESSION, T2).orElseThrow().messages()).hasSize(1);
  }

  /** A fact a caller wrote naming the turn in derivedFrom is not the engine's: never reached. */
  @Test
  void aCallerStatedDerivedFromIsNotReadByTheCascade() {
    longTerm.derivedSourcePolicy(DerivedSourcePolicy.RETIRE_EXCLUSIVE);
    sessions.append(
        SESSION,
        MemoryMessage.user("I moved to Lisbon.", T0),
        T0,
        com.integrallis.memory.api.provenance.Trust.REPORTED);
    var turn = turnId(0);
    longTerm.remember(
        MemoryRecord.create(
            "stated",
            SESSION,
            "semantic",
            "A caller's own note.",
            java.util.Map.of(Derivation.DERIVED_FROM_KEY, turn),
            T1),
        EMBEDDER.embed("A caller's own note."));

    forget(SESSION, turn, T2);

    assertThat(longTerm.get(SESSION, "stated").map(r -> r.validity().isValidAt(T2)))
        .isEqualTo(Optional.of(true));
  }

  // --- #512 review --------------------------------------------------------------------------

  /**
   * A session id cleared and used again is another incarnation: forgetting a turn of the new one
   * never reaches a fact promoted from the old one, even with the same turn id (turn ids are
   * times).
   */
  @Test
  void aReusedSessionIdDoesNotReachAnEarlierIncarnationsFacts() {
    longTerm.derivedSourcePolicy(DerivedSourcePolicy.RETIRE_EXCLUSIVE);
    sessions.append(
        SESSION,
        MemoryMessage.user("I moved to Lisbon.", T0),
        T0,
        com.integrallis.memory.api.provenance.Trust.REPORTED);
    sessions.extractAndStage(SESSION, new TurnExtractor(), T1);
    promote();
    var earlier = turnId(0);
    sessions.delete(SESSION, T1);
    sessions.append(
        SESSION,
        MemoryMessage.user("Unrelated words.", T0),
        T0,
        com.integrallis.memory.api.provenance.Trust.REPORTED);
    var again = turnId(0);
    assertThat(again).isEqualTo(earlier);

    var result = forget(SESSION, again, T2);

    assertThat(result.retired()).isEmpty();
    assertThat(current("user: I moved to Lisbon.")).isTrue();
  }

  /**
   * After consolidation folded the episodes promoted from two turns into one summary, forgetting
   * one turn reaches the summary through the retired episode and un-folds it (#530): the summary is
   * retired and the other episode reinstated as a new version, which forgetting its own turn then
   * reaches.
   */
  @Test
  void forgettingAFoldedEpisodesTurnReachesTheSummary() {
    longTerm.derivedSourcePolicy(DerivedSourcePolicy.RETIRE_EXCLUSIVE);
    twoTurnsExtractedAndPromoted();
    var lisbon = turnId(0);
    var bike = turnId(1);
    var folded =
        new Compaction("test")
            .consolidateOlderThan(
                longTerm,
                SESSION,
                com.integrallis.memory.api.model.MemoryType.EPISODIC.id(),
                java.time.Duration.ZERO,
                2,
                (texts, instruction) -> String.join(" | ", texts),
                EMBEDDER::embed,
                T2);
    assertThat(folded.summariesWritten()).isEqualTo(1);
    var summary =
        longTerm.records(SESSION).stream()
            .filter(
                r ->
                    r.metadata().containsKey(Derivation.DERIVED_FROM_KEY)
                        && r.content().contains(" | "))
            .findFirst()
            .orElseThrow();

    // #530: the summary is un-folded, and the bike episode comes back as a new version.
    var once = forget(SESSION, lisbon, T2.plusSeconds(1));
    assertThat(once.retired()).contains(summary.id());
    assertThat(
            longTerm
                .get(SESSION, summary.id())
                .orElseThrow()
                .validity()
                .isValidAt(T2.plusSeconds(2)))
        .isFalse();
    assertThat(once.reinstated()).hasSize(1);
    var bikeAgain = once.reinstated().getFirst();
    assertThat(longTerm.get(SESSION, bikeAgain).orElseThrow().content())
        .isEqualTo("user: I bought a red bike.");

    var twice = forget(SESSION, bike, T2.plusSeconds(3));
    assertThat(twice.retired()).contains(bikeAgain);
    assertThat(
            longTerm.get(SESSION, bikeAgain).orElseThrow().validity().isValidAt(T2.plusSeconds(4)))
        .isFalse();
  }

  /**
   * A turn compaction folded out of the transcript can still be forgotten: what was promoted from
   * it is found by its turn id and handed to the cascade; a folded turn not forgotten counts as
   * live for a fact that names it.
   */
  @Test
  void aCompactedTurnCanBeForgotten() {
    longTerm.derivedSourcePolicy(DerivedSourcePolicy.RETIRE_EXCLUSIVE);
    twoTurnsExtractedAndPromoted();
    var lisbon = turnId(0);
    sessions.update(SESSION, T2, stored -> stored.withMaxTokens(1));
    var folded = sessions.compact(SESSION, (texts, instruction) -> "earlier turns", 0, T2);
    assertThat(folded).isEqualTo(2);
    assertThat(sessions.get(SESSION, T2).orElseThrow().turn(lisbon)).isEmpty();

    var result = forget(SESSION, lisbon, T2.plusSeconds(1));

    assertThat(result.found()).isTrue();
    assertThat(result.retired()).containsExactly(fact("user: I moved to Lisbon.").id());
    assertThat(current("user: I bought a red bike.")).isTrue();
  }

  /**
   * The transcript and the cascade are two steps; forgetting the same turn again runs the cascade
   * again (a failed cascade is retried by asking again). Here the first call ran under {@code off}.
   */
  @Test
  void forgettingATurnAgainRunsTheCascadeAgain() {
    longTerm.derivedSourcePolicy(DerivedSourcePolicy.OFF);
    twoTurnsExtractedAndPromoted();
    var lisbon = turnId(0);
    assertThat(forget(SESSION, lisbon, T2).untouched()).hasSize(1);

    longTerm.derivedSourcePolicy(DerivedSourcePolicy.RETIRE_EXCLUSIVE);
    var again = forget(SESSION, lisbon, T2.plusSeconds(1));

    assertThat(again.found()).isTrue();
    assertThat(again.retired()).containsExactly(fact("user: I moved to Lisbon.").id());
  }

  /**
   * A fact another agent promoted from the session's turns is not the session owner's: forgetting
   * the turn leaves it as it is (the cascade is filtered by the owner's agent).
   */
  @Test
  void anotherAgentsPromotionFromTheSessionIsNotReached() {
    longTerm.derivedSourcePolicy(DerivedSourcePolicy.RETIRE_EXCLUSIVE);
    sessions.append(
        SESSION.withAgent("planner"),
        MemoryMessage.user("I moved to Lisbon.", T0),
        T0,
        com.integrallis.memory.api.provenance.Trust.REPORTED);
    sessions.extractAndStage(SESSION.withAgent("coder"), new TurnExtractor(), T1);
    promote();
    assertThat(fact("user: I moved to Lisbon.").scope().agentId()).contains("coder");

    var result = forget(SESSION, turnId(0), T2);

    assertThat(result.found()).isTrue();
    assertThat(result.retired()).isEmpty();
    assertThat(result.flagged()).isEmpty();
    assertThat(current("user: I moved to Lisbon.")).isTrue();
  }

  /**
   * What the usual cascade (#267) then does to memories derived from a retired fact is reported
   * apart: retired when the fact was its only source, flagged when another source is current.
   */
  @Test
  void theAnswerListsDownstreamRetirementsApart() {
    longTerm.derivedSourcePolicy(DerivedSourcePolicy.RETIRE_EXCLUSIVE);
    twoTurnsExtractedAndPromoted();
    var lisbon = fact("user: I moved to Lisbon.").id();
    var bike = fact("user: I bought a red bike.").id();
    var segment = MemoryScope.of("acme", "jordan");
    longTerm.remember(
        MemoryRecord.create(
            "only-lisbon",
            segment,
            "semantic",
            "Jordan lives in Lisbon (note).",
            java.util.Map.of(Derivation.DERIVED_FROM_KEY, lisbon),
            T1),
        EMBEDDER.embed("Jordan lives in Lisbon (note)."));
    longTerm.remember(
        MemoryRecord.create(
            "both",
            segment,
            "semantic",
            "Jordan rides a red bike in Lisbon.",
            java.util.Map.of(Derivation.DERIVED_FROM_KEY, lisbon + "," + bike),
            T1),
        EMBEDDER.embed("Jordan rides a red bike in Lisbon."));

    var result = forget(SESSION, turnId(0), T2);

    assertThat(result.retired()).containsExactly(lisbon);
    assertThat(result.downstreamRetired()).containsExactly("only-lisbon");
    assertThat(result.downstreamFlagged()).containsExactly("both");
  }

  /**
   * Owner decision 2026-12-05 ("also caller's own"): a session no agent opened, a fact the planner
   * promoted from it, and the planner forgetting the turn retires it.
   */
  @Test
  void theCallersOwnPromotionFromAUserOpenedSessionIsReached() {
    longTerm.derivedSourcePolicy(DerivedSourcePolicy.RETIRE_EXCLUSIVE);
    sessions.append(
        SESSION,
        MemoryMessage.user("I moved to Lisbon.", T0),
        T0,
        com.integrallis.memory.api.provenance.Trust.REPORTED);
    sessions.extractAndStage(SESSION.withAgent("planner"), new TurnExtractor(), T1);
    promote();

    var result = forget(SESSION.withAgent("planner"), turnId(0), T2);

    assertThat(result.retired()).containsExactly(fact("user: I moved to Lisbon.").id());
  }

  /**
   * A summary folding {@code folded} and citing {@code other}, written as a caller's stamped write.
   */
  private MemoryRecord foldingSummary(String id, MemoryRecord folded, String other) {
    var access = MemoryStore.CandidateAccess.system("test: writes the engine directly");
    var content = "Summary " + id + " of " + folded.content();
    longTerm.admit(
        MemoryRecord.create(
            id,
            SESSION,
            "semantic",
            content,
            java.util.Map.of(
                "authority",
                "AGENT",
                Derivation.DERIVED_FROM_KEY,
                folded.id() + "," + other,
                com.integrallis.memory.api.provenance.EngineProvenance.CITED_AS,
                "the summary's writer"),
            T1),
        EMBEDDER.embed(content),
        AdmissionSettings.defaults(),
        MemoryGovernor.none(),
        T1,
        access);
    var summary = longTerm.get(SESSION, id).orElseThrow();
    longTerm.invalidate(
        SESSION,
        folded.id(),
        com.integrallis.memory.api.temporal.InvalidationClaim.causedBy(
                T2, InvalidationReason.SUPERSEDED, summary.contentHash(), "test", T2)
            .withProvenance(id));
    return summary;
  }

  /**
   * #685: when a forgotten turn asks whether anything still supports a summary that folded its
   * memory, a citation the cascade does not follow ({@link MemoryStore.CitationReach}: a caller's
   * citation of a record it may not read) is a source that is not there, exactly as a citation of
   * an id nothing holds. Read as a current source instead, the summary citing the hidden record
   * would stay current where its twin citing a missing id is retired, telling the writer the hidden
   * record is still current.
   */
  @Test
  void anInertCitationKeepsNoSummarySupportedWhenATurnIsForgotten() {
    longTerm.derivedSourcePolicy(DerivedSourcePolicy.RETIRE_EXCLUSIVE);
    twoTurnsExtractedAndPromoted();
    var lisbonTurn = turnId(0);
    var bikeTurn = turnId(1);
    var hiddenText = "A note the summary's writer may not read.";
    longTerm.admit(
        MemoryRecord.create(
            "hidden", SESSION, "semantic", hiddenText, java.util.Map.of("authority", "HUMAN"), T1),
        EMBEDDER.embed(hiddenText),
        AdmissionSettings.defaults(),
        MemoryGovernor.none(),
        T1,
        MemoryStore.CandidateAccess.system("test: writes the engine directly"));
    foldingSummary("sum-hidden", fact("user: I moved to Lisbon."), "hidden");
    foldingSummary("sum-missing", fact("user: I bought a red bike."), "never-stored");
    longTerm.citationReach(
        (citing, cited) ->
            !(citing
                    .metadata()
                    .containsKey(com.integrallis.memory.api.provenance.EngineProvenance.CITED_AS)
                && cited.id().equals("hidden")));

    var viaHidden = forget(SESSION, lisbonTurn, T2.plusSeconds(1));
    var viaMissing = forget(SESSION, bikeTurn, T2.plusSeconds(2));

    assertThat(viaMissing.retired()).as("the twin citing a missing id").contains("sum-missing");
    assertThat(viaHidden.retired())
        .as("the summary citing a hidden, still-current record, retired alike")
        .contains("sum-hidden");
    assertThat(
            longTerm.get(SESSION, "hidden").orElseThrow().validity().isValidAt(T2.plusSeconds(3)))
        .isTrue();
  }
}
