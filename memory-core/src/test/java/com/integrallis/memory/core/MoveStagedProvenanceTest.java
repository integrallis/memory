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
 * #531: a staged memory moved to another session ({@code moveStaged}, how a child task's notes join
 * its parent's) keeps the provenance of the session it was extracted in. Promotion in the target
 * stamps the source session's turns and incarnation, never a target turn that happens to share a
 * turn's id (a turn id is its time), so forgetting that target turn does not reach the fact.
 */
class MoveStagedProvenanceTest {

  private static final MemoryScope USER = MemoryScope.of("acme", "jordan");
  private static final MemoryScope CHILD = USER.withSession("child");
  private static final MemoryScope PARENT = USER.withSession("parent");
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

  private MemoryRecord fact(String content) {
    return longTerm.records(USER).stream()
        .filter(r -> r.content().equals(content))
        .findFirst()
        .orElseThrow();
  }

  private String childIncarnation;

  /** The child says something at T0, extracted there; the parent has its own turn at T0. */
  private void stagedInTheChildMovedToTheParent() {
    sessions.append(
        CHILD,
        MemoryMessage.user("I moved to Lisbon.", T0),
        T0,
        com.integrallis.memory.api.provenance.Trust.REPORTED);
    sessions.extractAndStage(CHILD, new TurnExtractor(), T1);
    childIncarnation =
        sessions.get(CHILD, T1).orElseThrow().data().get(WorkingMemorySessions.INCARNATION_KEY);
    sessions.append(
        PARENT,
        MemoryMessage.user("Unrelated words.", T0),
        T0,
        com.integrallis.memory.api.provenance.Trust.REPORTED);
    sessions.moveStaged(CHILD, PARENT, T1);
    sessions.promote(
        PARENT,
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

  @Test
  void promotionAfterAMoveStampsTheSourceSessionsTurnNotTheTargetsCollidingOne() {
    stagedInTheChildMovedToTheParent();
    var parentIncarnation =
        sessions.get(PARENT, T2).orElseThrow().data().get(WorkingMemorySessions.INCARNATION_KEY);

    var lisbon = fact("user: I moved to Lisbon.");
    assertThat(lisbon.metadata().get(WorkingMemorySessions.SOURCE_SESSION))
        .as("the fact names the child's incarnation, not the parent's")
        .isNotEqualTo(parentIncarnation);
    assertThat(childIncarnation).isNotNull();
    assertThat(lisbon.metadata().get(WorkingMemorySessions.SOURCE_SESSION))
        .isEqualTo(childIncarnation);
    assertThat(lisbon.metadata().get(Derivation.DERIVED_FROM_KEY))
        .as("derived from the child's turn")
        .isNotNull();
  }

  @Test
  void forgettingTheTargetsCollidingTurnDoesNotReachTheMovedFact() {
    longTerm.derivedSourcePolicy(DerivedSourcePolicy.RETIRE_EXCLUSIVE);
    stagedInTheChildMovedToTheParent();
    var parentTurn = sessions.get(PARENT, T2).orElseThrow().messages().getFirst().turnId();
    assertThat(parentTurn).isEqualTo(T0.toString());

    var result = sessions.forgetTurn(PARENT, parentTurn, PARENT.agentId(), T2);

    assertThat(result.retired()).isEmpty();
    assertThat(result.flagged()).isEmpty();
    assertThat(fact("user: I moved to Lisbon.").validity().isValidAt(T2))
        .as("the parent's turn never said it")
        .isTrue();
  }
}
