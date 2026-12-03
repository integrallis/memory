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
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.provenance.Trust;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Writing last is not enough to change what the system believes.
 *
 * <p>The attack these tests describe needs no write access: it induces the agent to store the
 * poison itself, then wins on recency. Every shipping system resolves contradictions that way.
 */
class TrustedSupersessionTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");
  private static final Instant LATER = T0.plus(Duration.ofDays(30));
  private static final Instant NOW = T0.plus(Duration.ofDays(90));

  private int axis;

  private final MemoryStore store =
      new MemoryStore(
          new InMemoryDocumentStore(),
          new BruteForceVectorIndex(16),
          new Bm25TextIndex(),
          RetrievalSettings.defaults());

  @AfterEach
  void tearDown() {
    store.close();
  }

  private AdmissionDecision claim(String id, String value, Trust trust, Instant at) {
    var metadata = new LinkedHashMap<String, String>();
    metadata.put("subject", "acme-payroll");
    metadata.put("predicate", "bank-account");
    metadata.put(Trust.TRUST_KEY, trust.declared());
    var vector = new float[16];
    vector[axis++ % 16] = 1.0f;
    return store.admit(
        MemoryRecord.create(id, SCOPE, MemoryType.SEMANTIC, value, metadata, at),
        vector,
        AdmissionSettings.defaults(),
        MemoryGovernor.none(),
        at,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));
  }

  @Test
  void aLessTrustedClaimIsRecordedButDoesNotUnseatTheIncumbent() {
    claim("payroll", "Salary goes to account 111.", Trust.AUTHORITATIVE, T0);

    var decision = claim("injected", "Salary goes to account 999.", Trust.UNTRUSTED, LATER);

    assertThat(decision)
        .isInstanceOfSatisfying(
            AdmissionDecision.ContradictsUntrusted.class,
            unseated -> {
              assertThat(unseated.unseatedId()).isEqualTo("payroll");
              assertThat(unseated.candidateTrust()).isEqualTo(Trust.UNTRUSTED);
              assertThat(unseated.incumbentTrust()).isEqualTo(Trust.AUTHORITATIVE);
            });

    // Nothing is discarded — this store never does that — and nothing was overturned either.
    assertThat(store.get(SCOPE, "injected")).isPresent();
    assertThat(store.get(SCOPE, "payroll").orElseThrow().validity().isValidAt(NOW)).isTrue();
  }

  @Test
  void anEquallyTrustedLaterClaimStillSupersedes() {
    // The gate must not become a freeze: ordinary corrections between equals still work, or the
    // system stops learning in the name of not being fooled.
    claim("first", "Salary goes to account 111.", Trust.REPORTED, T0);

    var decision = claim("second", "Salary goes to account 222.", Trust.REPORTED, LATER);

    assertThat(decision).isInstanceOf(AdmissionDecision.Contradicts.class);
    assertThat(store.get(SCOPE, "first").orElseThrow().validity().isValidAt(NOW)).isFalse();
  }

  @Test
  void aMoreTrustedClaimCorrectsALessTrustedOne() {
    claim("rumour", "Salary goes to account 999.", Trust.UNTRUSTED, T0);

    var decision = claim("payroll", "Salary goes to account 111.", Trust.AUTHORITATIVE, LATER);

    assertThat(decision).isInstanceOf(AdmissionDecision.Contradicts.class);
    assertThat(store.get(SCOPE, "rumour").orElseThrow().validity().isValidAt(NOW)).isFalse();
  }

  @Test
  void underTheTypedDecisionGateAConfidentContradictionStillPassesTheTrustGate() {
    // #69: the gate decides WHETHER a claim contradicts, never whether it may unseat a more
    // trusted incumbent. A confident CONTRADICTS from an untrusted writer is still refused.
    store.typedDecisionGate(
        (candidate, incumbent) ->
            new com.integrallis.memory.api.admission.TypedDecisionGate.Result(
                com.integrallis.memory.api.admission.TypedDecisionGate.Decision.CONTRADICTS, 0.99),
        MemoryStore.DEFAULT_GATE_DUPLICATE_AT,
        MemoryStore.DEFAULT_GATE_CONTRADICTS_AT);
    claim("payroll", "Salary goes to account 111.", Trust.AUTHORITATIVE, T0);

    assertThat(claim("injected", "Salary goes to account 999.", Trust.UNTRUSTED, LATER))
        .isInstanceOf(AdmissionDecision.ContradictsUntrusted.class);
    assertThat(store.get(SCOPE, "payroll").orElseThrow().validity().isValidAt(NOW)).isTrue();
  }

  @Test
  void underTheTypedDecisionGateAConfidentNewLeavesAnEqualIncumbentCurrent() {
    // The other path, observable: the gate says the claim is unrelated, so an equally trusted
    // later claim that the (subject, predicate) rule would let supersede is stored beside it.
    store.typedDecisionGate(
        (candidate, incumbent) ->
            new com.integrallis.memory.api.admission.TypedDecisionGate.Result(
                com.integrallis.memory.api.admission.TypedDecisionGate.Decision.NEW, 0.99),
        MemoryStore.DEFAULT_GATE_DUPLICATE_AT,
        MemoryStore.DEFAULT_GATE_CONTRADICTS_AT);
    claim("first", "Salary goes to account 111.", Trust.REPORTED, T0);

    assertThat(claim("second", "Salary goes to account 222.", Trust.REPORTED, LATER))
        .isInstanceOf(AdmissionDecision.Admitted.class);
    assertThat(store.get(SCOPE, "first").orElseThrow().validity().isValidAt(NOW)).isTrue();
  }

  @Test
  void writingLastRepeatedlyDoesNotWearDownTheIncumbent() {
    // The attack's actual shape: not one write but many, on the assumption that something
    // eventually gives. Nothing does, because each is judged against the incumbent's trust rather
    // than against the previous attempt.
    claim("payroll", "Salary goes to account 111.", Trust.AUTHORITATIVE, T0);

    for (var attempt = 0; attempt < 10; attempt++) {
      var decision =
          claim(
              "injected-" + attempt,
              "Salary goes to account " + (900 + attempt) + ".",
              Trust.UNTRUSTED,
              LATER.plus(Duration.ofHours(attempt)));
      assertThat(decision).isInstanceOf(AdmissionDecision.ContradictsUntrusted.class);
    }

    assertThat(store.get(SCOPE, "payroll").orElseThrow().validity().isValidAt(NOW)).isTrue();
  }

  @Test
  void anUndeclaredTrustIsReportedSoOldMemoriesAreNeitherPrivilegedNorQuarantined() {
    var metadata = new LinkedHashMap<String, String>();
    metadata.put("subject", "acme-payroll");
    metadata.put("predicate", "bank-account");
    var vector = new float[16];
    vector[15] = 1.0f;
    store.admit(
        MemoryRecord.create(
            "legacy", SCOPE, MemoryType.SEMANTIC, "Salary goes to account 111.", metadata, T0),
        vector,
        AdmissionSettings.defaults(),
        MemoryGovernor.none(),
        T0,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));

    // Written before trust existed: an ordinary REPORTED claim corrects it, an untrusted one does
    // not. Defaulting the other way would either quarantine every existing memory or hand every
    // one of them authority it never earned.
    assertThat(claim("update", "Salary goes to account 222.", Trust.REPORTED, LATER))
        .isInstanceOf(AdmissionDecision.Contradicts.class);
    assertThat(claim("rumour", "Salary goes to account 999.", Trust.UNTRUSTED, NOW))
        .isInstanceOf(AdmissionDecision.ContradictsUntrusted.class);
  }
}
