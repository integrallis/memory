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
import com.integrallis.memory.api.admission.WritePolicies;
import com.integrallis.memory.api.admission.WritePolicy;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.inference.FactExtractor;
import com.integrallis.memory.api.model.DerivedSourcePolicy;
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.provenance.Trust;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * When a session turn restates a claim the store already holds from the same incarnation, the held
 * claim gains the turn as a source instead of being replaced (#72 review B1). Only a turn at least
 * as trusted as the claim may add support (N1): otherwise an untrusted echo would keep a user's
 * fact current after the user's turn was forgotten, and the claim must stay held as the weakest
 * author of the turns it came from (#651). Each other guard of the merge is pinned here too (N2):
 * another incarnation, a closed claim, a write policy that refuses the writer, and an erasure since
 * the read.
 */
class SessionSupportMergeTest {

  private static final MemoryScope SESSION = MemoryScope.of("acme", "ada").withSession("s-1");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant T1 = Instant.parse("2026-03-01T00:01:00Z");
  private static final Instant T2 = Instant.parse("2026-03-01T00:02:00Z");
  private static final String CLAIM = "Ada works at Initech.";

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

  /** States Ada's employer as the text says it; nothing for any other text. */
  private static final FactExtractor FACTS =
      text ->
          text.contains("Globex")
              ? List.of(
                  FactExtractor.Fact.single("ada", "employer", "Globex", "Ada works at Globex."))
              : text.contains("Initech")
                  ? List.of(FactExtractor.Fact.single("ada", "employer", "Initech", CLAIM))
                  : List.of();

  private final MemoryStore longTerm =
      new MemoryStore(
          new InMemoryDocumentStore(),
          new BruteForceVectorIndex(16),
          null,
          RetrievalSettings.defaults().semanticOnly());
  private final WorkingMemorySessions sessions =
      new WorkingMemorySessions(new InMemoryDocumentStore(), longTerm);

  @BeforeEach
  void retireExclusive() {
    longTerm.derivedSourcePolicy(DerivedSourcePolicy.RETIRE_EXCLUSIVE);
  }

  @AfterEach
  void tearDown() {
    longTerm.close();
  }

  private void say(String text, Instant at, Trust trust) {
    sessions.append(SESSION, MemoryMessage.user(text, at), at, trust);
  }

  private void extractAndPromote(Instant at) {
    sessions.extractAndStage(SESSION, new TurnClaimExtractor(FACTS, List.of()), at);
    sessions.promote(
        SESSION,
        EMBEDDER,
        AdmissionSettings.defaults(),
        MemoryGovernor.none(),
        at,
        true,
        WriteAuthority.AGENT,
        Trust.REPORTED,
        MemoryStore.CandidateAccess.system("test: writes the engine directly"));
  }

  private MemoryRecord claim(String object) {
    return longTerm.records(SESSION).stream()
        .filter(r -> object.equals(r.metadata().get("object")))
        .findFirst()
        .orElseThrow();
  }

  private List<String> turnsOf(MemoryRecord record) {
    return com.integrallis.memory.api.model.Derivation.sourceIdsOf(
        record.metadata().get(WorkingMemorySessions.SOURCE_TURNS));
  }

  private String turnId(int index) {
    return sessions.get(SESSION, T2).orElseThrow().messages().get(index).turnId();
  }

  private boolean holds(MemoryRecord record) {
    return longTerm.get(SESSION.segment(), record.id()).orElseThrow().holdsAt(T2, T2);
  }

  // ---- N1: trust ----

  @Test
  void anUntrustedEchoOfAUsersClaimAddsNoSupportSoForgettingTheUserRetiresIt() {
    say(CLAIM, T0, Trust.REPORTED);
    say("Heard that " + CLAIM, T0.plusSeconds(1), Trust.UNTRUSTED);
    extractAndPromote(T1);

    var held = claim("Initech");
    assertThat(Trust.of(held.metadata()))
        .as("the user's claim keeps its trust")
        .isEqualTo(Trust.REPORTED);
    assertThat(turnsOf(held)).as("the untrusted echo is not a source").hasSize(1);

    var forgotten = sessions.forgetTurn(SESSION, turnId(0), SESSION.agentId(), T2);
    assertThat(forgotten.retired()).contains(held.id());
    assertThat(holds(held)).isFalse();
  }

  @Test
  void aUserRestatingAnUntrustedClaimSupportsItAndLeavesItUntrusted() {
    say("Heard that " + CLAIM, T0, Trust.UNTRUSTED);
    say(CLAIM, T0.plusSeconds(1), Trust.REPORTED);
    extractAndPromote(T1);

    var held = claim("Initech");
    assertThat(Trust.of(held.metadata())).as("never raised by a merge").isEqualTo(Trust.UNTRUSTED);
    assertThat(turnsOf(held)).hasSize(2);
  }

  // ---- N2: the merge's other guards, against one held claim ----

  /** A restatement of the held claim from a new turn of the same incarnation. */
  private MemoryRecord restatementOf(MemoryRecord held) {
    return held.withMetadata(WorkingMemorySessions.SOURCE_TURNS, "turn-restating")
        .withMetadata(WriteAuthority.KEY, WriteAuthority.AGENT.name());
  }

  private MemoryRecord heldClaim() {
    say(CLAIM, T0, Trust.REPORTED);
    extractAndPromote(T1);
    return claim("Initech");
  }

  @Test
  void aRestatementFromTheSameIncarnationMerges() {
    var held = heldClaim();
    assertThat(longTerm.addSessionSupport(restatementOf(held), longTerm.erasureEpoch(SESSION), T2))
        .isTrue();
    assertThat(turnsOf(longTerm.get(SESSION.segment(), held.id()).orElseThrow()))
        .contains("turn-restating")
        .hasSize(2);
  }

  @Test
  void theSameTextFromAnotherIncarnationIsNotMerged() {
    var held = heldClaim();
    var other =
        restatementOf(held)
            .withMetadata(WorkingMemorySessions.SOURCE_SESSION, "another-incarnation");
    assertThat(longTerm.addSessionSupport(other, longTerm.erasureEpoch(SESSION), T2)).isFalse();
    assertThat(turnsOf(longTerm.get(SESSION.segment(), held.id()).orElseThrow())).hasSize(1);
  }

  @Test
  void aClaimNoLongerCurrentIsNotMerged() {
    var held = heldClaim();
    say("Ada left Initech and works at Globex now.", T1.plusSeconds(1), Trust.REPORTED);
    extractAndPromote(T2);
    assertThat(holds(held)).as("superseded by the Globex claim").isFalse();

    assertThat(longTerm.addSessionSupport(restatementOf(held), longTerm.erasureEpoch(SESSION), T2))
        .isFalse();
    assertThat(turnsOf(longTerm.get(SESSION.segment(), held.id()).orElseThrow())).hasSize(1);
  }

  @Test
  void aWritePolicyThatRefusesTheWriterStopsTheMerge() {
    var held = heldClaim();
    longTerm.writePolicies(WritePolicies.of(WritePolicy.of("HUMAN", "ALL"), Map.of()));
    assertThat(longTerm.addSessionSupport(restatementOf(held), longTerm.erasureEpoch(SESSION), T2))
        .isFalse();
    assertThat(turnsOf(longTerm.get(SESSION.segment(), held.id()).orElseThrow())).hasSize(1);
  }

  @Test
  void aMergeReadBeforeAnErasureIsRefused() {
    var held = heldClaim();
    var readBefore = longTerm.erasureEpoch(SESSION) - 1;
    assertThat(longTerm.addSessionSupport(restatementOf(held), readBefore, T2)).isFalse();
    assertThat(turnsOf(longTerm.get(SESSION.segment(), held.id()).orElseThrow())).hasSize(1);
  }
}
