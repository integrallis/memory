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
import com.integrallis.memory.api.model.Derivation;
import com.integrallis.memory.api.model.DerivedSourcePolicy;
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * #528: whether a retired episode was folded into a summary is decided by a fold id the fold
 * records (the summary's id on the fold's claim), not by the summary's current content hash. A
 * later change to the summary's metadata (a staleSource mark, a pin) changes that hash, and the
 * cascade then no longer recognised the fold: forgetting a folded episode's turn missed the
 * summary.
 */
class FoldIdentityTest {

  private static final MemoryScope SESSION = MemoryScope.of("acme", "jordan").withSession("s-1");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant T1 = Instant.parse("2026-03-01T00:01:00Z");
  private static final Instant T2 = Instant.parse("2026-03-01T00:02:00Z");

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

  /** Two turns promoted as two episodes, folded by compaction into one summary. */
  private MemoryRecord foldedSummary() {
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
    return longTerm.records(SESSION).stream()
        .filter(r -> r.metadata().containsKey(Derivation.DERIVED_FROM_KEY))
        .filter(r -> r.content().contains(" | "))
        .findFirst()
        .orElseThrow();
  }

  /**
   * Marked {@code staleSource} after the fold (here written directly; the cascade marks a summary
   * this way when another source of it retires), the summary is still reached. Forgetting a folded
   * turn un-folds it (#530), so it is retired, not flagged.
   */
  @Test
  void aSummaryMarkedStaleIsStillReachedByForgettingAFoldedEpisodesTurn() {
    longTerm.derivedSourcePolicy(DerivedSourcePolicy.FLAG);
    var summary = foldedSummary();
    longTerm.remember(
        summary.withMetadata(Derivation.STALE_SOURCE_KEY, "elsewhere"),
        EMBEDDER.embed(summary.content()));
    assertThat(longTerm.get(SESSION, summary.id()).orElseThrow().contentHash())
        .isNotEqualTo(summary.contentHash());

    var forgotten = sessions.forgetTurn(SESSION, turnId(0), SESSION.agentId(), T2.plusSeconds(1));

    assertThat(forgotten.retired())
        .as("the marked summary is still reached")
        .contains(summary.id());
  }

  @Test
  void aSummaryWhoseMetadataChangedSinceTheFoldIsStillReached() {
    longTerm.derivedSourcePolicy(DerivedSourcePolicy.FLAG);
    var summary = foldedSummary();
    // Pinned after the fold: a metadata change, so a new content hash.
    longTerm.remember(
        summary.withMetadata(LifecycleMaintenance.PINNED_KEY, "true"),
        EMBEDDER.embed(summary.content()));
    assertThat(longTerm.get(SESSION, summary.id()).orElseThrow().contentHash())
        .isNotEqualTo(summary.contentHash());

    var forgotten = sessions.forgetTurn(SESSION, turnId(0), SESSION.agentId(), T2.plusSeconds(1));

    assertThat(forgotten.retired())
        .as("forgetting a folded episode's turn reaches the summary it was folded into")
        .contains(summary.id());
  }

  @Test
  void theFoldsClaimNamesTheSummary() {
    var summary = foldedSummary();
    var episodes =
        longTerm.records(SESSION).stream()
            .filter(r -> r.metadata().containsKey(WorkingMemorySessions.SOURCE_TURNS))
            .toList();
    assertThat(episodes).hasSize(2);
    for (var episode : episodes) {
      assertThat(episode.validity().invalidations())
          .anyMatch(claim -> claim.provenanceRef().equals(java.util.Optional.of(summary.id())));
    }
  }
}
