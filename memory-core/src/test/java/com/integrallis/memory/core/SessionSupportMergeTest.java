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
  private static final MemoryScope OTHER = MemoryScope.of("acme", "ada").withSession("s-2");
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

  private final InMemoryDocumentStore longTermDocuments = new InMemoryDocumentStore();
  private final MemoryStore longTerm =
      new MemoryStore(
          longTermDocuments,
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
    say(SESSION, text, at, trust);
  }

  private void say(MemoryScope session, String text, Instant at, Trust trust) {
    sessions.append(session, MemoryMessage.user(text, at), at, trust);
  }

  private void extractAndPromote(Instant at) {
    extractAndPromote(SESSION, at);
  }

  private void extractAndPromote(MemoryScope session, Instant at) {
    sessions.extractAndStage(session, new TurnClaimExtractor(FACTS, List.of()), at);
    sessions.promote(
        session,
        EMBEDDER,
        AdmissionSettings.defaults(),
        MemoryGovernor.none(),
        at,
        true,
        WriteAuthority.AGENT,
        Trust.REPORTED,
        MemoryStore.CandidateAccess.system("test: writes the engine directly"),
        java.util.Map.of());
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
    return turnId(SESSION, index);
  }

  private String turnId(MemoryScope session, int index) {
    return sessions.get(session, T2).orElseThrow().messages().get(index).turnId();
  }

  private List<WorkingMemorySessions.TurnRef> refsOf(MemoryRecord record) {
    return WorkingMemorySessions.TurnRef.decodeAll(
        record.metadata().get(WorkingMemorySessions.SOURCE_TURN_REFS));
  }

  private List<MemoryRecord> claims() {
    return longTerm.records(SESSION).stream()
        .filter(r -> r.metadata().containsKey("predicate"))
        .toList();
  }

  private boolean holds(MemoryRecord record) {
    return longTerm.get(SESSION.segment(), record.id()).orElseThrow().holdsAt(T2, T2);
  }

  // ---- N1: trust ----

  @Test
  void anUntrustedEchoOfAUsersClaimAddsNoSupportSoForgettingTheUserRetiresIt() {
    var journal =
        new java.util.ArrayList<com.integrallis.memory.api.admission.AdmissionJournal.Entry>();
    longTerm.admissionJournal(
        com.integrallis.memory.api.admission.AdmissionJournal.inMemory(journal));
    longTerm.repetitionCounter(true);
    say(CLAIM, T0, Trust.REPORTED);
    say("Heard that " + CLAIM, T0.plusSeconds(1), Trust.UNTRUSTED);
    extractAndPromote(T1);

    var held = claim("Initech");
    assertThat(Trust.of(held.metadata()))
        .as("the user's claim keeps its trust")
        .isEqualTo(Trust.REPORTED);
    assertThat(turnsOf(held)).as("the untrusted echo is not a source").hasSize(1);
    // J1: the echo leaves a trace, as an admission duplicate does: a journal line and, under the
    // repetition counter, one repetition on the claim it repeats.
    var echoTurn = sessions.get(SESSION, T2).orElseThrow().messages().get(1).id();
    assertThat(journal)
        .filteredOn(
            e ->
                e.recordId().equals(held.id())
                    && e.outcome()
                        == com.integrallis.memory.api.admission.AdmissionJournal.Outcome
                            .EXACT_DUPLICATE)
        .singleElement()
        .satisfies(
            e ->
                assertThat(e.detail())
                    .contains(echoTurn)
                    .contains("UNTRUSTED")
                    .contains("REPORTED")
                    .contains("not added as support"));
    assertThat(com.integrallis.memory.api.model.Repetitions.count(held.metadata())).isEqualTo(1);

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
  void theSameTextFromAnotherIncarnationIsAddedAsASessionQualifiedReference() {
    var held = heldClaim();
    var other =
        restatementOf(held)
            .withMetadata(WorkingMemorySessions.SOURCE_SESSION, "another-incarnation");
    assertThat(longTerm.addSessionSupport(other, longTerm.erasureEpoch(SESSION), T2)).isTrue();
    var merged = longTerm.get(SESSION.segment(), held.id()).orElseThrow();
    assertThat(turnsOf(merged)).as("its own session's turns only").hasSize(1);
    assertThat(refsOf(merged))
        .containsExactly(
            new WorkingMemorySessions.TurnRef("s-1", "another-incarnation", "turn-restating"));
    assertThat(merged.metadata().get(com.integrallis.memory.api.model.Derivation.DERIVED_FROM_KEY))
        .as("another session's turn is never named in derivedFrom (D1)")
        .isEqualTo(
            held.metadata().get(com.integrallis.memory.api.model.Derivation.DERIVED_FROM_KEY));
  }

  // ---- owner decision 2026-12-08: a restatement from another session never overwrites ----

  private void twoSessionsStateTheClaim(Trust first, Trust second) {
    say(SESSION, CLAIM, T0, first);
    extractAndPromote(SESSION, T0.plusSeconds(10));
    say(OTHER, "Again: " + CLAIM, T0.plusSeconds(20), second);
    extractAndPromote(OTHER, T1);
  }

  @Test
  void twoSessionsAtEqualTrustBothSupportTheClaimForgettingTheFirstSessionsTurnFirst() {
    twoSessionsStateTheClaim(Trust.REPORTED, Trust.REPORTED);
    assertThat(claims()).hasSize(1);
    var held = claim("Initech");
    assertThat(held.scope().sessionId()).as("not overwritten by s-2").contains("s-1");
    assertThat(turnsOf(held)).hasSize(1);
    assertThat(refsOf(held))
        .extracting(WorkingMemorySessions.TurnRef::sessionId)
        .containsExactly("s-2");

    var first = sessions.forgetTurn(SESSION, turnId(SESSION, 0), SESSION.agentId(), T2);
    assertThat(first.retired()).doesNotContain(held.id());
    assertThat(first.flagged()).contains(held.id());
    assertThat(holds(held)).as("s-2's turn still supports it").isTrue();

    var second = sessions.forgetTurn(OTHER, turnId(OTHER, 0), OTHER.agentId(), T2);
    assertThat(second.retired()).contains(held.id());
    assertThat(holds(held)).isFalse();
  }

  @Test
  void twoSessionsAtEqualTrustBothSupportTheClaimForgettingTheSecondSessionsTurnFirst() {
    twoSessionsStateTheClaim(Trust.REPORTED, Trust.REPORTED);
    var held = claim("Initech");

    var first = sessions.forgetTurn(OTHER, turnId(OTHER, 0), OTHER.agentId(), T2);
    assertThat(first.retired()).doesNotContain(held.id());
    assertThat(first.flagged()).contains(held.id());
    assertThat(holds(held)).as("s-1's turn still supports it").isTrue();

    var second = sessions.forgetTurn(SESSION, turnId(SESSION, 0), SESSION.agentId(), T2);
    assertThat(second.retired()).contains(held.id());
    assertThat(holds(held)).isFalse();
  }

  @Test
  void aLowerTrustSecondSessionNeitherOverwritesNorSupportsTheClaim() {
    var journal =
        new java.util.ArrayList<com.integrallis.memory.api.admission.AdmissionJournal.Entry>();
    longTerm.admissionJournal(
        com.integrallis.memory.api.admission.AdmissionJournal.inMemory(journal));
    twoSessionsStateTheClaim(Trust.REPORTED, Trust.UNTRUSTED);

    assertThat(claims()).hasSize(1);
    var held = claim("Initech");
    assertThat(held.scope().sessionId()).as("not overwritten by s-2").contains("s-1");
    assertThat(Trust.of(held.metadata())).isEqualTo(Trust.REPORTED);
    assertThat(turnsOf(held)).hasSize(1);
    assertThat(refsOf(held)).isEmpty();
    assertThat(journal)
        .filteredOn(
            e ->
                e.recordId().equals(held.id())
                    && e.outcome()
                        == com.integrallis.memory.api.admission.AdmissionJournal.Outcome
                            .EXACT_DUPLICATE)
        .singleElement()
        .satisfies(e -> assertThat(e.detail()).contains("not added as support"));

    var forgotten = sessions.forgetTurn(SESSION, turnId(SESSION, 0), SESSION.agentId(), T2);
    assertThat(forgotten.retired()).contains(held.id());
  }

  @Test
  void aHigherTrustSecondSessionSupportsTheClaimWithoutRaisingIt() {
    twoSessionsStateTheClaim(Trust.UNTRUSTED, Trust.REPORTED);
    var held = claim("Initech");
    assertThat(held.scope().sessionId()).contains("s-1");
    assertThat(Trust.of(held.metadata())).as("never raised").isEqualTo(Trust.UNTRUSTED);
    assertThat(turnsOf(held)).hasSize(1);
    assertThat(refsOf(held)).hasSize(1);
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

  // ---- #697: what a cross-session restatement leaves in the journal and in its references ----

  @Test
  void aCrossSessionRestatementIsJournalledAsACountAndNeverByTheOtherSessionsIds() {
    var journal =
        new java.util.ArrayList<com.integrallis.memory.api.admission.AdmissionJournal.Entry>();
    longTerm.admissionJournal(
        com.integrallis.memory.api.admission.AdmissionJournal.inMemory(journal));
    twoSessionsStateTheClaim(Trust.REPORTED, Trust.REPORTED);
    var held = claim("Initech");
    var ref = refsOf(held).getFirst();
    assertThat(ref.sessionId()).isEqualTo("s-2");

    var line =
        assertThat(journal)
            .filteredOn(
                e ->
                    e.recordId().equals(held.id())
                        && e.outcome()
                            == com.integrallis.memory.api.admission.AdmissionJournal.Outcome
                                .EXACT_DUPLICATE)
            .singleElement()
            .actual()
            .detail();
    // Grant holders read journal lines through /journal and the projection's log.md, and the other
    // session's ids are not theirs to see: its turns are counted, never named, in any encoding.
    assertThat(line).contains("1 turn(s) of another session").contains("added as support");
    var encoder = java.util.Base64.getUrlEncoder().withoutPadding();
    for (var part : List.of(ref.sessionId(), ref.incarnation(), ref.turnId())) {
      assertThat(line)
          .as(part)
          .doesNotContain(part)
          .doesNotContain(
              encoder.encodeToString(part.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    }
    assertThat(line).doesNotContain(ref.encode());
  }

  @Test
  void malformedReferencesAreSkippedAndForgettingStillReachesTheValidOnes() {
    twoSessionsStateTheClaim(Trust.REPORTED, Trust.REPORTED);
    var held = claim("Initech");
    var valid = refsOf(held).getFirst().encode();
    // Only the engine writes wm.sourceTurnRefs; corrupt or legacy data is written past it here:
    // too few parts, too many, and three parts that are not base64url, ahead of the valid one.
    var key =
        longTermDocuments.keysWithPrefix("").stream()
            .filter(
                k -> {
                  var stored = longTermDocuments.get(k).orElse("");
                  return stored.contains(held.id())
                      && valid.equals(
                          safeDecode(stored)
                              .map(r -> r.metadata().get(WorkingMemorySessions.SOURCE_TURN_REFS))
                              .orElse(null));
                })
            .findFirst()
            .orElseThrow();
    var stored = longTermDocuments.get(key).orElseThrow();
    var corrupt =
        MemoryStore.decodeStored(stored)
            .withMetadata(
                WorkingMemorySessions.SOURCE_TURN_REFS, "not-a-ref,a.b,a.b.c.d,!!.##.$$," + valid);
    longTermDocuments.put(
        key,
        MemoryStore.stamp(
            MemoryStore.stampOf(stored),
            com.integrallis.memory.core.codec.MemoryRecordCodec.encode(corrupt)));
    assertThat(refsOf(longTerm.get(SESSION.segment(), held.id()).orElseThrow()))
        .as("the malformed entries name no turn; the valid one after them still does")
        .containsExactly(WorkingMemorySessions.TurnRef.decodeAll(valid).getFirst());

    var first = sessions.forgetTurn(SESSION, turnId(SESSION, 0), SESSION.agentId(), T2);
    assertThat(first.retired()).doesNotContain(held.id());
    assertThat(holds(held))
        .as("s-2's turn, named after the malformed entries, supports it")
        .isTrue();

    var second = sessions.forgetTurn(OTHER, turnId(OTHER, 0), OTHER.agentId(), T2);
    assertThat(second.retired()).contains(held.id());
    assertThat(holds(held)).isFalse();
  }

  private static java.util.Optional<MemoryRecord> safeDecode(String stored) {
    try {
      return java.util.Optional.of(MemoryStore.decodeStored(stored));
    } catch (RuntimeException notARecord) {
      return java.util.Optional.empty();
    }
  }

  // ---- G1, owner decision 2026-12-08: a deleted session no longer supports a claim ----

  @Test
  void aClaimWhoseOtherSupportingSessionWasDeletedIsRetiredWithTheLastLiveTurn() {
    twoSessionsStateTheClaim(Trust.REPORTED, Trust.REPORTED);
    var held = claim("Initech");
    sessions.delete(OTHER, T1.plusSeconds(1));

    var forgotten = sessions.forgetTurn(SESSION, turnId(SESSION, 0), SESSION.agentId(), T2);
    assertThat(forgotten.retired()).contains(held.id());
    assertThat(holds(held)).isFalse();
  }

  // ---- E1: caller-supplied turn ids are never decoded ----

  @Test
  void aCallerTurnIdWithEncodingCharactersIsForgottenLikeAnyOther() {
    var ids = List.of("evt|42|abc", "a|b|%G1", "100%", "a+b", "%E0%A4%A", "x|y");
    var at = T0;
    for (var id : ids) {
      // A segment each, so no two of them restate one claim.
      var session = MemoryScope.of("acme", "ada-" + ids.indexOf(id)).withSession("s");
      sessions.append(session, MemoryMessage.user(CLAIM, at).withId(id), at, Trust.REPORTED);
      extractAndPromote(session, at.plusSeconds(1));
      var held =
          longTerm.records(session).stream()
              .filter(r -> r.metadata().containsKey("predicate"))
              .toList();
      assertThat(held).as("turn %s", id).hasSize(1);
      assertThat(held.getFirst().metadata().get(WorkingMemorySessions.SOURCE_TURNS)).isEqualTo(id);
      var forgotten = sessions.forgetTurn(session, id, session.agentId(), at.plusSeconds(2));
      assertThat(forgotten.found()).as("turn %s", id).isTrue();
      assertThat(forgotten.retired()).as("turn %s", id).contains(held.getFirst().id());
      at = at.plusSeconds(10);
    }
  }

  @Test
  void aMalformedCallerTurnIdInTheSegmentNeverBreaksAnotherForget() {
    var odd = MemoryScope.of("acme", "ada").withSession("odd");
    sessions.append(
        odd, MemoryMessage.user("Ada works at Globex.", T0).withId("a|b|%G1"), T0, Trust.REPORTED);
    extractAndPromote(odd, T0.plusSeconds(1));
    say(SESSION, CLAIM, T0.plusSeconds(2), Trust.REPORTED);
    extractAndPromote(SESSION, T1);

    var forgotten = sessions.forgetTurn(SESSION, turnId(SESSION, 0), SESSION.agentId(), T2);
    assertThat(forgotten.found()).isTrue();
  }
}
