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
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.api.temporal.InvalidationClaim;
import com.integrallis.memory.api.temporal.InvalidationReason;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Adversarial review of PR #456: each test states the invariant it expects and currently fails. */
@Timeout(30)
class Review456Test {

  /** One virtual thread per task: the common pool can be a single worker on CI. */
  private static final java.util.concurrent.Executor VIRTUAL =
      task -> Thread.ofVirtual().start(task);

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final MemoryScope OTHER = MemoryScope.of("acme", "sam");
  private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");

  private static final TypedDecisionGate ALWAYS_DUPLICATE =
      (c, i) -> new TypedDecisionGate.Result(TypedDecisionGate.Decision.DUPLICATE, 0.95);

  /** A perfect oracle: same text is a duplicate, different text on the key contradicts. */
  private static final TypedDecisionGate ORACLE =
      (c, i) ->
          new TypedDecisionGate.Result(
              c.content().equals(i.content())
                  ? TypedDecisionGate.Decision.DUPLICATE
                  : TypedDecisionGate.Decision.CONTRADICTS,
              0.95);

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

  private MemoryRecord record(
      MemoryScope scope, String id, String text, Instant at, Map<String, String> extra) {
    var metadata = new HashMap<String, String>();
    metadata.put("subject", "project-alpha");
    metadata.put("predicate", "owner");
    metadata.putAll(extra);
    return MemoryRecord.create(id, scope, MemoryType.SEMANTIC, text, metadata, at);
  }

  private float[] vector() {
    var v = new float[16];
    v[axis++ % 16] = 1.0f;
    return v;
  }

  private AdmissionDecision admit(MemoryRecord r) {
    return store.admit(
        r,
        vector(),
        AdmissionSettings.defaults(),
        MemoryGovernor.none(),
        r.createdAt(),
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));
  }

  private AdmissionDecision supersede(String id, MemoryRecord replacement, Instant now) {
    return store.supersede(
        SCOPE,
        id,
        null,
        replacement,
        vector(),
        AdmissionSettings.defaults(),
        MemoryGovernor.none(),
        now,
        "writer",
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));
  }

  private long openOnKey() {
    return store.history(SCOPE, "project-alpha", "owner").stream()
        .filter(r -> r.validity().isOpenValidity() && r.validity().isCurrentRecord())
        .count();
  }

  // ---------------------------------------------------------------------------------------------
  // D1. A quota refusal on supersede (the PUT route) retires the old version with nothing in its
  //     place. supersede() closes the old version and then calls admit(), whose quota check
  // refuses.
  // ---------------------------------------------------------------------------------------------
  @Test
  void quotaRefusedSupersedeLeavesTheOldVersionCurrent() {
    store.admissionQuota(new InMemoryAdmissionQuota(1));
    var agent = Map.of(WriteAuthority.KEY, WriteAuthority.AGENT.name());
    assertThat(admit(record(SCOPE, "m1", "Alice owns project alpha.", T0, agent)))
        .isInstanceOf(AdmissionDecision.Admitted.class);

    var decision =
        supersede(
            "m1", record(SCOPE, "m2", "Bob owns project alpha.", T0.plusSeconds(1), agent), T0);

    assertThat(decision).isInstanceOf(AdmissionDecision.Refused.class);
    // "Refused ... nothing was closed and nothing written" (MemoryApiController PUT comment).
    assertThat(store.get(SCOPE, "m1").orElseThrow().validity().isOpenValidity())
        .as("a refused update must not retire the memory it was refused for")
        .isTrue();
    assertThat(openOnKey()).isEqualTo(1);
  }

  // ---------------------------------------------------------------------------------------------
  // D2. With the gate on, an update (supersede) whose replacement the gate calls DUPLICATE of the
  //     version supersede() has just closed is dropped as ExactDuplicate: memory retired, nothing
  // in
  //     its place. gateIncumbent() deliberately falls back to "the latest recorded" closed claim.
  // ---------------------------------------------------------------------------------------------
  @Test
  void aGatedRephraseUpdateKeepsACurrentReading() {
    admit(record(SCOPE, "m1", "Alice owns project alpha.", T0, Map.of()));
    store.typedDecisionGate(ALWAYS_DUPLICATE, 0.7, 0.8);

    supersede(
        "m1",
        record(SCOPE, "m2", "Alice is the owner of project alpha.", T0.plusSeconds(1), Map.of()),
        T0.plusSeconds(1));

    assertThat(openOnKey()).as("an update must leave something current on the key").isEqualTo(1);
  }

  // ---------------------------------------------------------------------------------------------
  // D3. A fact reasserted after a retraction is stored again without the gate (#125), but with the
  //     gate on it is swallowed as ExactDuplicate of the RETRACTED record: gate and no-gate paths
  //     decide differently, and the gate's DUPLICATE skips alreadyHoldsReading's validity check.
  // ---------------------------------------------------------------------------------------------
  @Test
  void aFactReassertedAfterRetractionIsStoredAgainWithTheGateOn() {
    admit(record(SCOPE, "m1", "Alice owns project alpha.", T0, Map.of()));
    store.invalidate(
        SCOPE,
        "m1",
        InvalidationClaim.of(
            T0.plusSeconds(10), InvalidationReason.RETRACTED, "u", T0.plusSeconds(10)));
    store.typedDecisionGate(ORACLE, 0.7, 0.8);

    var again =
        admit(record(SCOPE, "m2", "Alice owns project alpha.", T0.plusSeconds(20), Map.of()));

    assertThat(again).isNotInstanceOf(AdmissionDecision.ExactDuplicate.class);
    assertThat(openOnKey()).isEqualTo(1);
  }

  /** Control for D3: the same sequence with no gate stores the reassertion. */
  @Test
  void controlWithoutGate_reassertionAfterRetractionIsStored() {
    admit(record(SCOPE, "m1", "Alice owns project alpha.", T0, Map.of()));
    store.invalidate(
        SCOPE,
        "m1",
        InvalidationClaim.of(
            T0.plusSeconds(10), InvalidationReason.RETRACTED, "u", T0.plusSeconds(10)));

    var again =
        admit(record(SCOPE, "m2", "Alice owns project alpha.", T0.plusSeconds(20), Map.of()));

    assertThat(again).isNotInstanceOf(AdmissionDecision.ExactDuplicate.class);
    assertThat(openOnKey()).isEqualTo(1);
  }

  // ---------------------------------------------------------------------------------------------
  // D4. The gate is asked about a different incumbent than decide() supersedes. gateIncumbent()
  //     picks the latest-valid open claim; decide() picks the most-trusted open claim with
  //     different content. An untrusted planted claim with a later validFrom becomes what every
  //     gated admission on the key is compared with -- the shield decide()'s comment warns about.
  //     Even a perfect oracle gate then drops a trusted correction.
  // ---------------------------------------------------------------------------------------------
  @Test
  void aPerfectGateDecidesAsTheNoGateRuleDoesWithAPlantedUntrustedClaim() {
    var trusted = Map.of(Trust.TRUST_KEY, Trust.AUTHORITATIVE.name());
    var untrusted = Map.of(Trust.TRUST_KEY, Trust.UNTRUSTED.name());
    admit(record(SCOPE, "y", "Alice owns project alpha.", T0, trusted));
    assertThat(
            admit(record(SCOPE, "x", "Mallory owns project alpha.", T0.plusSeconds(5), untrusted)))
        .isInstanceOf(AdmissionDecision.ContradictsUntrusted.class);
    store.typedDecisionGate(ORACLE, 0.7, 0.8);

    var correction =
        admit(record(SCOPE, "c", "Mallory owns project alpha.", T0.plusSeconds(10), trusted));

    // No gate: decide() skips x (same content), supersedes y => Contradicts. Gate: ExactDuplicate
    // of the untrusted x, and the trusted correction is never stored.
    assertThat(correction).isInstanceOf(AdmissionDecision.Contradicts.class);
  }

  /** Control for D4: the same sequence with no gate supersedes y. */
  @Test
  void controlWithoutGate_trustedCorrectionSupersedes() {
    var trusted = Map.of(Trust.TRUST_KEY, Trust.AUTHORITATIVE.name());
    var untrusted = Map.of(Trust.TRUST_KEY, Trust.UNTRUSTED.name());
    admit(record(SCOPE, "y", "Alice owns project alpha.", T0, trusted));
    admit(record(SCOPE, "x", "Mallory owns project alpha.", T0.plusSeconds(5), untrusted));

    var correction =
        admit(record(SCOPE, "c", "Mallory owns project alpha.", T0.plusSeconds(10), trusted));

    assertThat(correction).isInstanceOf(AdmissionDecision.Contradicts.class);
  }

  // ---------------------------------------------------------------------------------------------
  // D5. On the supersede (PUT) route the gate -- a model call -- still runs under the write lock:
  //     supersede() holds writeLock and calls admit(), which calls askGate(). A write to another
  //     segment blocks for the whole classification.
  // ---------------------------------------------------------------------------------------------
  @Test
  void theGateDoesNotRunUnderTheWriteLockOnTheSupersedeRoute() throws Exception {
    admit(record(SCOPE, "m1", "Alice owns project alpha.", T0, Map.of()));
    var otherWriteCompleted = new AtomicBoolean();
    store.typedDecisionGate(
        (c, i) -> {
          if (c.id().equals("m1b")) {
            return new TypedDecisionGate.Result(TypedDecisionGate.Decision.NEW, 0.95);
          }
          if (c.id().equals("m2")) {
            var other =
                CompletableFuture.runAsync(
                    () -> admit(record(OTHER, "s1", "Sam owns beta.", T0, Map.of())), VIRTUAL);
            try {
              other.get(2, TimeUnit.SECONDS);
              otherWriteCompleted.set(true);
            } catch (Exception timedOut) {
              // blocked on the write lock
            }
          }
          return new TypedDecisionGate.Result(TypedDecisionGate.Decision.CONTRADICTS, 0.95);
        },
        0.7,
        0.8);

    // A second current claim on the key (the gate calls it NEW), so the update has an incumbent
    // to be classified against once m1 is closed: the gate is never asked about m1 itself (D2).
    admit(record(SCOPE, "m1b", "Carol owns project alpha.", T0, Map.of()));
    supersede(
        "m1", record(SCOPE, "m2", "Bob owns project alpha.", T0.plusSeconds(1), Map.of()), T0);

    assertThat(otherWriteCompleted)
        .as("another segment's write proceeds during classification")
        .isTrue();
  }

  // D7. The one-argument setter installs contradicts>=0.7 although DEFAULT_GATE_CONTRADICTS_AT is
  //     0.8 and the server default is 0.8: one setting, two meanings by entry point.
  @Test
  void theOneArgumentGateSetterUsesTheDeclaredContradictionDefault() {
    store.typedDecisionGate(ORACLE);
    assertThat(store.describeSupersessionPath())
        .contains("contradicts>=" + MemoryStore.DEFAULT_GATE_CONTRADICTS_AT);
  }
}
