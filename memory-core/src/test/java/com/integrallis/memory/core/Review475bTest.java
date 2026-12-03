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

import com.integrallis.memory.api.admission.AdmissionDecision;
import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.MemoryGovernor;
import com.integrallis.memory.api.admission.TypedDecisionGate;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.provenance.Trust;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Review of #475 at 5cbcbc23: the dreaming-acceptance preparation. Each test mirrors what
 * ProposalReview.accept does (ProposalReview.java:331-354): atomicallyGated(records the proposal
 * adds), then engine.atomically(segment, ...), then the admissions/supersessions of each change.
 */
class Review475bTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");
  private static final AdmissionSettings SETTINGS = AdmissionSettings.defaults();

  private static final TypedDecisionGate CONTRADICTS =
      (c, i) -> new TypedDecisionGate.Result(TypedDecisionGate.Decision.CONTRADICTS, 0.95);

  private final MemoryStore store =
      new MemoryStore(
          new InMemoryDocumentStore(),
          new BruteForceVectorIndex(16),
          new Bm25TextIndex(),
          RetrievalSettings.defaults());
  private int axis;

  @AfterEach
  void tearDown() {
    store.close();
  }

  private float[] vector() {
    var v = new float[16];
    v[axis++ % 16] = 1;
    return v;
  }

  private static MemoryRecord claim(
      String id, String predicate, String text, Instant at, Map<String, String> extra) {
    var metadata = new HashMap<String, String>(extra);
    metadata.put("subject", "project-alpha");
    metadata.put("predicate", predicate);
    return MemoryRecord.create(id, JORDAN, MemoryType.SEMANTIC, text, metadata, at);
  }

  private AdmissionDecision admit(MemoryRecord r) {
    return store.admit(
        r,
        vector(),
        SETTINGS,
        MemoryGovernor.none(),
        r.createdAt(),
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));
  }

  // ---------------------------------------------------------------------------------------------
  // F1. A PII policy that redacts changes the text between preparation and admission:
  //     ProposalReview prepares the stamped records (ProposalReview.java:337), then
  //     SecuredMemoryStore.admit applies REDACT (SecuredMemoryStore.java:803-815) under the lock.
  //     preparedKey includes the content, so the admission finds no answer: `assert false` in
  //     preparedAnswer (AssertionError under -ea, which Gradle tests run with), the rule in prod.
  // ---------------------------------------------------------------------------------------------
  @Test
  void aRedactedProposalRecordStillFindsItsPreparedAnswer() {
    admit(claim("m1", "owner", "Alice owns project alpha.", T0, Map.of()));
    store.typedDecisionGate(CONTRADICTS, 0.7, 0.8);
    var proposed =
        claim(
            "p1",
            "owner",
            "Bob (bob@example.com) owns project alpha.",
            T0.plusSeconds(1),
            Map.of());
    var redacted = proposed.withContent("Bob ([EMAIL]) owns project alpha.");

    // Edited from the review's version, which prepared `proposed` and admitted `redacted`: the
    // fix prepares the record admission will store, after every rewrite admission applies
    // (ProposalReview prepares SecuredMemoryStore.admissible(record)). ProposalReviewGateTest
    // holds the end-to-end case with REDACT on.
    assertThat(proposed.content()).isNotEqualTo(redacted.content());
    store.atomicallyGated(
        List.of(MemoryStore.GateCandidate.of(redacted)),
        SETTINGS,
        MemoryStore.CandidateAccess.system("test: writes the engine directly"),
        () ->
            store.atomically(
                JORDAN,
                snapshot ->
                    store.admit(
                        redacted,
                        vector(),
                        SETTINGS,
                        MemoryGovernor.none(),
                        T0.plusSeconds(1),
                        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                            "test: writes the engine directly"))));

    assertThat(store.gateUnderLockFallbacks()).isZero();
    assertThat(store.gateAnswersUsed()).isEqualTo(1);
  }

  // ---------------------------------------------------------------------------------------------
  // F2. A dreaming SUPERSEDE change with a replacement (ProposalReview.java:541-551) is prepared
  //     with excludeId = null, so when the target is the most-trusted open claim the gate is asked
  //     about the very version the change closes (D2 again). Under the hold the target is closed,
  //     the answer is stale and the rule decides. The PUT route asks about the other claim
  //     (excludeId) and uses the answer; the dreaming route never can.
  // ---------------------------------------------------------------------------------------------
  @Test
  void aDreamingSupersedeIsNotAskedAboutTheVersionItCloses() {
    admit(
        claim(
            "t",
            "owner",
            "Alice owns project alpha.",
            T0,
            Map.of(Trust.TRUST_KEY, "AUTHORITATIVE")));
    admit(
        claim("o", "owner", "Carol owns project alpha.", T0, Map.of(Trust.TRUST_KEY, "UNTRUSTED")));
    var asked = new java.util.concurrent.ConcurrentLinkedQueue<String>();
    store.typedDecisionGate(
        (c, i) -> {
          asked.add(i.id());
          return new TypedDecisionGate.Result(TypedDecisionGate.Decision.CONTRADICTS, 0.95);
        },
        0.7,
        0.8);
    var replacement = claim("r", "owner", "Bob owns project alpha.", T0.plusSeconds(1), Map.of());

    // Edited from the review's version: the preparation names the version the change closes, as
    // ProposalReview now does for a SUPERSEDE (the PUT route's excludeId).
    store.atomicallyGated(
        List.of(MemoryStore.GateCandidate.replacing(replacement, "t")),
        SETTINGS,
        MemoryStore.CandidateAccess.system("test: writes the engine directly"),
        () ->
            store.atomically(
                JORDAN,
                snapshot ->
                    store.supersede(
                        JORDAN,
                        "t",
                        null,
                        replacement,
                        vector(),
                        SETTINGS,
                        MemoryGovernor.none(),
                        T0.plusSeconds(1),
                        "dreaming",
                        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                            "test: writes the engine directly"))));

    assertThat(asked).as("never asked about the version the change closes").doesNotContain("t");
    assertThat(store.gateStaleFallbacks()).isZero();
  }

  // ---------------------------------------------------------------------------------------------
  // F3. gated(List) puts answers in a LinkedHashMap keyed by preparedKey, then pairs entry k with
  //     candidates.get(k) (MemoryStore gated(List...)). Two records of one proposal with the same
  //     key (same claim text, different ids) collapse to one entry, every later entry is checked
  //     against the wrong candidate, the batch reads as stale on every attempt, the gate is asked
  //     3x for everything, and the rule decides the whole proposal. Nothing moved meanwhile.
  // ---------------------------------------------------------------------------------------------
  @Test
  void twoRecordsWithOneClaimDoNotMakeAnUnchangedBatchStale() {
    admit(claim("m1", "owner", "Alice owns project alpha.", T0, Map.of()));
    admit(claim("m2", "lead", "Dana leads project alpha.", T0, Map.of()));
    store.typedDecisionGate(CONTRADICTS, 0.7, 0.8);
    var a = claim("p1", "owner", "Bob owns project alpha.", T0.plusSeconds(1), Map.of());
    var aAgain = claim("p2", "owner", "Bob owns project alpha.", T0.plusSeconds(2), Map.of());
    var b = claim("p3", "lead", "Erin leads project alpha.", T0.plusSeconds(1), Map.of());

    store.atomicallyGated(
        List.of(
            MemoryStore.GateCandidate.of(a),
            MemoryStore.GateCandidate.of(aAgain),
            MemoryStore.GateCandidate.of(b)),
        SETTINGS,
        MemoryStore.CandidateAccess.system("test: writes the engine directly"),
        () -> null);

    assertThat(store.gateReRuns()).as("nothing moved while the gate was asked").isZero();
    assertThat(store.gateStaleFallbacks()).isZero();
  }
}
