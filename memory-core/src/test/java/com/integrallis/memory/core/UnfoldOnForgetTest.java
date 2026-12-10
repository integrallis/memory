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
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.inference.Summarizer;
import com.integrallis.memory.api.model.DerivedSourcePolicy;
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.api.temporal.InvalidationReason;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * #530, owner decision "un-fold": forgetting the turn of an episode compaction folded into a
 * summary, under {@code flag} or {@code retire-exclusive}, retires the summary as {@code
 * SOURCE_RETIRED} naming the turn and reinstates its remaining folded episodes as new versions, so
 * the forgotten turn's text stops being served through the summary while the rest stays recallable.
 * No summariser runs for it; the next compaction folds the reinstated episodes again. Under {@code
 * off} nothing changes.
 */
class UnfoldOnForgetTest {

  private static final MemoryScope SESSION = MemoryScope.of("acme", "jordan").withSession("s-1");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant T1 = Instant.parse("2026-03-01T00:01:00Z");
  private static final Instant T2 = Instant.parse("2026-03-01T00:02:00Z");
  private static final Instant T3 = Instant.parse("2026-03-01T00:03:00Z");
  private static final Instant T4 = Instant.parse("2026-03-01T00:04:00Z");

  private static final String LISBON = "user: I moved to Lisbon.";
  private static final String BIKE = "user: I bought a red bike.";
  private static final String CHESS = "user: I play chess on Fridays.";

  /** One direction per distinct text, so recall cannot confuse two texts. */
  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var vector = new float[32];
          vector[Math.floorMod(text.hashCode(), 32)] = 1;
          return vector;
        }

        @Override
        public int dimension() {
          return 32;
        }
      };

  private final AtomicInteger summarised = new AtomicInteger();
  private final Summarizer joining =
      (texts, instruction) -> {
        summarised.incrementAndGet();
        return String.join(" | ", texts);
      };

  private final MemoryStore longTerm =
      new MemoryStore(
          new InMemoryDocumentStore(),
          new BruteForceVectorIndex(32),
          null,
          RetrievalSettings.defaults().semanticOnly());
  private final WorkingMemorySessions sessions =
      new WorkingMemorySessions(new InMemoryDocumentStore(), longTerm);

  @AfterEach
  void tearDown() {
    longTerm.close();
  }

  /** The turn ids, read before any is forgotten (forgetting one removes it from the transcript). */
  private List<String> turns;

  private String turnId(int index) {
    return turns.get(index);
  }

  /** The current episodes that are new versions of folded ones, not the originals. */
  private List<MemoryRecord> reinstated() {
    return currentRecords().stream()
        .filter(r -> !r.metadata().containsKey(Compaction.SUMMARY_KEY))
        .filter(r -> !originals.contains(r.id()))
        .toList();
  }

  private final java.util.Set<String> originals = new java.util.HashSet<>();

  /** Three turns, each extracted into its own episode and promoted. */
  private void threeTurnsPromoted() {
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
    sessions.append(
        SESSION,
        MemoryMessage.user("I play chess on Fridays.", T0.plusSeconds(2)),
        T0,
        com.integrallis.memory.api.provenance.Trust.REPORTED);
    sessions.extractAndStage(SESSION, new TurnExtractor(), T1);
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
    turns =
        sessions.get(SESSION, T1).orElseThrow().messages().stream()
            .map(MemoryMessage::turnId)
            .toList();
    longTerm.records(SESSION).forEach(r -> originals.add(r.id()));
  }

  private Compaction.CompactionStats compact(Instant at) {
    return new Compaction("test")
        .consolidateOlderThan(
            longTerm,
            SESSION,
            MemoryType.EPISODIC.id(),
            Duration.ZERO,
            2,
            joining,
            EMBEDDER::embed,
            at);
  }

  /** The three episodes folded into one summary; answers it. */
  private MemoryRecord folded() {
    threeTurnsPromoted();
    assertThat(compact(T2).summariesWritten()).isEqualTo(1);
    var summary = summary();
    originals.add(summary.id());
    assertThat(summary.content()).contains("Lisbon", "red bike", "chess");
    return summary;
  }

  private MemoryRecord summary() {
    return currentRecords().stream()
        .filter(r -> r.metadata().containsKey(Compaction.SUMMARY_KEY))
        .findFirst()
        .orElseThrow();
  }

  private static boolean isCurrent(MemoryRecord record) {
    return record.validity().isOpenValidity() && record.validity().isCurrentRecord();
  }

  private List<MemoryRecord> currentRecords() {
    return longTerm.records(SESSION).stream().filter(UnfoldOnForgetTest::isCurrent).toList();
  }

  private List<String> recalled(String query) {
    return longTerm.recall(SESSION, EMBEDDER.embed(query), 10, MemoryFilter.any(), T4).stream()
        .map(MemoryRecord::content)
        .toList();
  }

  @ParameterizedTest
  @EnumSource(
      value = DerivedSourcePolicy.class,
      names = {"FLAG", "RETIRE_EXCLUSIVE"})
  void forgettingAFoldedTurnRetiresTheSummaryAndReinstatesTheRest(DerivedSourcePolicy policy) {
    longTerm.derivedSourcePolicy(policy);
    var summary = folded();
    var calls = summarised.get();

    var result = sessions.forgetTurn(SESSION, turnId(0), SESSION.agentId(), T3);

    assertThat(summarised.get()).as("un-folding calls no summariser").isEqualTo(calls);
    assertThat(result.retired()).contains(summary.id());
    var closed = longTerm.get(SESSION, summary.id()).orElseThrow();
    assertThat(isCurrent(closed)).isFalse();
    assertThat(closed.validity().invalidations())
        .anyMatch(
            claim ->
                claim.reason() == InvalidationReason.SOURCE_RETIRED
                    && claim.provenanceRef().equals(java.util.Optional.of(turnId(0))));

    // The remaining folded episodes are current again, as new versions that keep their turns.
    var reinstated = reinstated();
    assertThat(reinstated).hasSize(2);
    assertThat(reinstated).extracting(MemoryRecord::content).containsExactlyInAnyOrder(BIKE, CHESS);
    assertThat(reinstated)
        .extracting(r -> r.metadata().get(WorkingMemorySessions.SOURCE_TURNS))
        .containsExactlyInAnyOrder(turnId(1), turnId(2));

    // No current record, and nothing recall serves, carries the forgotten turn's text.
    assertThat(currentRecords())
        .extracting(MemoryRecord::content)
        .noneMatch(c -> c.contains("Lisbon"));
    for (var query : List.of(LISBON, summary.content(), BIKE, CHESS)) {
      assertThat(recalled(query)).noneMatch(c -> c.contains("Lisbon"));
    }
    assertThat(recalled(BIKE)).contains(BIKE);
    assertThat(recalled(CHESS)).contains(CHESS);
  }

  @ParameterizedTest
  @EnumSource(
      value = DerivedSourcePolicy.class,
      names = {"FLAG", "RETIRE_EXCLUSIVE"})
  void theNextCompactionFoldsTheReinstatedEpisodesAgain(DerivedSourcePolicy policy) {
    longTerm.derivedSourcePolicy(policy);
    folded();
    sessions.forgetTurn(SESSION, turnId(0), SESSION.agentId(), T3);

    var again = compact(T4);

    assertThat(again.summariesWritten()).isEqualTo(1);
    assertThat(again.consolidated()).isEqualTo(2);
    var refolded = summary();
    assertThat(refolded.content()).contains("red bike", "chess").doesNotContain("Lisbon");
  }

  /** A reinstated episode is still its turn's: forgetting that turn later reaches it. */
  @Test
  void aReinstatedEpisodeIsReachedByForgettingItsOwnTurn() {
    longTerm.derivedSourcePolicy(DerivedSourcePolicy.RETIRE_EXCLUSIVE);
    folded();
    sessions.forgetTurn(SESSION, turnId(0), SESSION.agentId(), T3);
    var bike =
        reinstated().stream()
            .filter(r -> r.content().equals(BIKE))
            .map(MemoryRecord::id)
            .findFirst()
            .orElseThrow();

    var second = sessions.forgetTurn(SESSION, turnId(1), SESSION.agentId(), T4);

    assertThat(second.retired()).contains(bike);
    assertThat(currentRecords()).extracting(MemoryRecord::content).containsExactly(CHESS);
  }

  /**
   * A summary folded into a later summary is un-folded too: what it folded besides the forgotten
   * turn comes back, and nothing carrying the forgotten text does.
   */
  @Test
  void aSummaryFoldedIntoALaterSummaryIsUnfoldedThroughIt() {
    longTerm.derivedSourcePolicy(DerivedSourcePolicy.FLAG);
    folded();
    sessions.append(
        SESSION,
        MemoryMessage.user("I adopted a cat.", T3),
        T3,
        com.integrallis.memory.api.provenance.Trust.REPORTED);
    sessions.extractAndStage(SESSION, new TurnExtractor(), T3);
    sessions.promote(
        SESSION,
        EMBEDDER,
        AdmissionSettings.defaults(),
        MemoryGovernor.none(),
        T3,
        true,
        com.integrallis.memory.api.provenance.WriteAuthority.AGENT,
        com.integrallis.memory.api.provenance.Trust.REPORTED,
        MemoryStore.CandidateAccess.system("test: writes the engine directly"),
        java.util.Map.of());
    longTerm.records(SESSION).forEach(r -> originals.add(r.id()));
    assertThat(compact(T4.plusSeconds(60)).summariesWritten()).isEqualTo(1);
    assertThat(summary().content()).contains("Lisbon", "cat");

    originals.add(summary().id());
    sessions.forgetTurn(SESSION, turnId(0), SESSION.agentId(), T4.plusSeconds(120));

    assertThat(reinstated()).hasSize(3);
    assertThat(currentRecords())
        .extracting(MemoryRecord::content)
        .containsExactlyInAnyOrder(BIKE, CHESS, "user: I adopted a cat.");
  }

  @Test
  void underOffNothingChanges() {
    longTerm.derivedSourcePolicy(DerivedSourcePolicy.OFF);
    var summary = folded();
    var before = longTerm.records(SESSION);

    var result = sessions.forgetTurn(SESSION, turnId(0), SESSION.agentId(), T3);

    assertThat(result.untouched()).contains(summary.id());
    assertThat(result.retired()).isEmpty();
    assertThat(longTerm.records(SESSION)).containsExactlyInAnyOrderElementsOf(before);
    assertThat(isCurrent(longTerm.get(SESSION, summary.id()).orElseThrow())).isTrue();
  }
}
