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
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.api.temporal.InvalidationClaim;
import com.integrallis.memory.api.temporal.InvalidationReason;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * #456 review follow-ups for the typed decision gate and the admission quota: the gate on every
 * write route runs outside the write lock; a gate that fails, times out or answers nonsense leaves
 * the (subject, predicate) rule to decide and is counted; an answer is re-validated on the
 * incumbent's validity as well as its id and content; the quota is per writer, not per role.
 */
@Timeout(30)
class GateAndQuotaReviewTest {

  /** One virtual thread per task: the common pool can be a single worker on CI. */
  private static final java.util.concurrent.Executor VIRTUAL =
      task -> Thread.ofVirtual().start(task);

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final MemoryScope SAM = MemoryScope.of("acme", "sam");
  private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");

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
    v[axis++ % 16] = 1.0f;
    return v;
  }

  private MemoryRecord claim(MemoryScope scope, String id, String text, Instant at) {
    return claim(scope, id, text, at, Map.of());
  }

  private MemoryRecord claim(
      MemoryScope scope, String id, String text, Instant at, Map<String, String> extra) {
    var metadata = new HashMap<String, String>(extra);
    metadata.put("subject", "project-alpha");
    metadata.put("predicate", "owner");
    return MemoryRecord.create(id, scope, MemoryType.SEMANTIC, text, metadata, at);
  }

  private AdmissionDecision admit(MemoryRecord record) {
    return store.admit(
        record,
        vector(),
        AdmissionSettings.defaults(),
        MemoryGovernor.none(),
        record.createdAt(),
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));
  }

  // ---- D5: every write route classifies outside the write lock ----

  @Test
  void theAdmitForSupersessionRouteClassifiesOutsideTheLock() throws Exception {
    admit(claim(JORDAN, "j1", "Alice owns project alpha.", T0));
    var entered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    store.typedDecisionGate(
        (c, i) -> {
          if (c.id().equals("j2")) {
            entered.countDown();
            await(release);
          }
          return new TypedDecisionGate.Result(TypedDecisionGate.Decision.CONTRADICTS, 0.95);
        },
        0.7,
        0.8);

    var pending =
        CompletableFuture.supplyAsync(
            () ->
                store.admitForSupersession(
                    claim(JORDAN, "j2", "Bob owns project alpha.", T0.plusSeconds(1)),
                    vector(),
                    AdmissionSettings.defaults(),
                    T0.plusSeconds(1),
                    store.erasureEpoch(JORDAN),
                    com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                        "test: writes the engine directly")),
            VIRTUAL);
    assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
    var other =
        CompletableFuture.supplyAsync(() -> admit(claim(SAM, "s1", "Sam owns beta.", T0)), VIRTUAL);
    assertThat(other.get(5, TimeUnit.SECONDS)).isInstanceOf(AdmissionDecision.Admitted.class);
    release.countDown();
    assertThat(pending.get(5, TimeUnit.SECONDS)).isInstanceOf(AdmissionDecision.Contradicts.class);
  }

  // ---- stillAnswers includes validity ----

  @Test
  void anIncumbentRetractedDuringClassificationIsNotTheOneTheAnswerIsAppliedTo() throws Exception {
    admit(claim(JORDAN, "j1", "Alice owns project alpha.", T0));
    var entered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var asked = new java.util.concurrent.ConcurrentLinkedQueue<String>();
    store.typedDecisionGate(
        (c, i) -> {
          asked.add(i.id());
          if (asked.size() == 1) {
            entered.countDown();
            await(release);
          }
          return new TypedDecisionGate.Result(TypedDecisionGate.Decision.DUPLICATE, 0.95);
        },
        0.7,
        0.8);

    var pending =
        CompletableFuture.supplyAsync(
            () -> admit(claim(JORDAN, "j2", "Alice is the owner of alpha.", T0.plusSeconds(20))),
            VIRTUAL);
    assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
    store.invalidate(
        JORDAN,
        "j1",
        InvalidationClaim.of(
            T0.plusSeconds(10), InvalidationReason.RETRACTED, "u", T0.plusSeconds(10)));
    release.countDown();

    // The DUPLICATE was about a reading that is no longer believed: never applied.
    assertThat(pending.get(5, TimeUnit.SECONDS))
        .isNotInstanceOf(AdmissionDecision.ExactDuplicate.class);
    assertThat(asked).containsExactly("j1");
    assertThat(store.gateReRuns()).isEqualTo(1);
  }

  // ---- gate failure never fails admission ----

  @Test
  void aGateThatThrowsLeavesTheSubjectPredicateRuleToDecide() {
    admit(claim(JORDAN, "j1", "Alice owns project alpha.", T0));
    store.typedDecisionGate(
        (c, i) -> {
          throw new IllegalStateException("model unavailable");
        },
        0.7,
        0.8);

    assertThat(admit(claim(JORDAN, "j2", "Bob owns project alpha.", T0.plusSeconds(1))))
        .isInstanceOf(AdmissionDecision.Contradicts.class);
    assertThat(store.gateFailures()).isEqualTo(1);
  }

  @Test
  void aGateAnsweringNaNIsAFailure() {
    admit(claim(JORDAN, "j1", "Alice owns project alpha.", T0));
    store.typedDecisionGate(
        (c, i) -> new TypedDecisionGate.Result(TypedDecisionGate.Decision.NEW, Double.NaN),
        0.7,
        0.8);

    assertThat(admit(claim(JORDAN, "j2", "Bob owns project alpha.", T0.plusSeconds(1))))
        .isInstanceOf(AdmissionDecision.Contradicts.class);
    assertThat(store.gateFailures()).isEqualTo(1);
  }

  @Test
  void aGateThatTimesOutLeavesTheSubjectPredicateRuleToDecide() {
    admit(claim(JORDAN, "j1", "Alice owns project alpha.", T0));
    store.typedDecisionGate(
        (c, i) -> {
          await(new CountDownLatch(1));
          return new TypedDecisionGate.Result(TypedDecisionGate.Decision.NEW, 0.99);
        },
        0.7,
        0.8,
        Duration.ofMillis(200));

    var started = System.nanoTime();
    assertThat(admit(claim(JORDAN, "j2", "Bob owns project alpha.", T0.plusSeconds(1))))
        .isInstanceOf(AdmissionDecision.Contradicts.class);
    assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(5));
    assertThat(store.gateFailures()).isEqualTo(1);
    assertThat(store.describeSupersessionPath()).contains("timeout=PT0.2S");
  }

  // ---- counters: what was used, what was thrown away, and why the rule decided ----

  @Test
  void anAnswerThatArrivesAfterTheTimeoutIsCountedAsLateAndNeverUsed() throws Exception {
    admit(claim(JORDAN, "j1", "Alice owns project alpha.", T0));
    var release = new CountDownLatch(1);
    var finished = new CountDownLatch(1);
    store.typedDecisionGate(
        (c, i) -> {
          await(release);
          finished.countDown();
          return new TypedDecisionGate.Result(TypedDecisionGate.Decision.NEW, 0.99);
        },
        0.7,
        0.8,
        Duration.ofMillis(100));

    assertThat(admit(claim(JORDAN, "j2", "Bob owns project alpha.", T0.plusSeconds(1))))
        .isInstanceOf(AdmissionDecision.Contradicts.class);
    release.countDown();
    assertThat(finished.await(5, TimeUnit.SECONDS)).isTrue();
    // The classification finished after the admission had moved on: discarded, not used.
    var deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
    while (store.gateAnswersDiscarded() == 0 && System.nanoTime() < deadline) {
      Thread.onSpinWait();
    }
    assertThat(store.gateFailures()).isEqualTo(1);
    assertThat(store.gateAnswersDiscarded()).isEqualTo(1);
    assertThat(store.gateAnswersUsed()).isZero();
  }

  @Test
  void aStaleAnswerIsDiscardedAndTheRuleAfterRepeatedStalenessIsAStaleFallback() {
    admit(claim(JORDAN, "j1", "Alice owns project alpha.", T0));
    var n = new java.util.concurrent.atomic.AtomicInteger();
    store.typedDecisionGate(
        (c, i) -> {
          if (c.id().equals("target")) {
            var k = n.incrementAndGet();
            try {
              CompletableFuture.supplyAsync(
                      () ->
                          admit(
                              claim(
                                  JORDAN,
                                  "noise-" + k,
                                  "Owner " + k + " owns project alpha.",
                                  T0.plusSeconds(k))),
                      VIRTUAL)
                  .get(5, TimeUnit.SECONDS);
            } catch (Exception e) {
              throw new IllegalStateException(e);
            }
            return new TypedDecisionGate.Result(TypedDecisionGate.Decision.NEW, 0.99);
          }
          return new TypedDecisionGate.Result(TypedDecisionGate.Decision.CONTRADICTS, 0.99);
        },
        0.7,
        0.8);

    admit(claim(JORDAN, "target", "Dana owns project alpha.", T0.plusSeconds(100)));

    assertThat(store.gateStaleFallbacks()).isEqualTo(1);
    assertThat(store.gateUnderLockFallbacks()).isZero();
    assertThat(store.gateAnswersDiscarded()).isEqualTo(MemoryStore.MAX_GATE_ATTEMPTS);
    // Each noise admission used its own answer.
    assertThat(store.gateAnswersUsed()).isEqualTo(MemoryStore.MAX_GATE_ATTEMPTS);
  }

  @Test
  void anAdmissionUnderAHeldLockWithNoPreparedAnswerFailsLoudlyInTests() {
    admit(claim(JORDAN, "j1", "Alice owns project alpha.", T0));
    store.typedDecisionGate(
        (c, i) -> new TypedDecisionGate.Result(TypedDecisionGate.Decision.NEW, 0.99), 0.7, 0.8);

    // A route that holds the write lock and admits a claim with an incumbent, having prepared no
    // gate answer, is a wiring defect: in tests (assertions on) it fails, never silently falls
    // back.
    org.assertj.core.api.Assertions.assertThatThrownBy(
            () ->
                store.atomically(
                    JORDAN,
                    snapshot ->
                        admit(claim(JORDAN, "j2", "Bob owns project alpha.", T0.plusSeconds(1)))))
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining("no prepared gate answer");
  }

  // ---- property: a perfect oracle gate decides as the (subject, predicate) rule does ----

  @Test
  void aPerfectOracleGateReachesTheUngatedDecisionOverRandomSequences() {
    TypedDecisionGate oracle =
        (c, i) ->
            new TypedDecisionGate.Result(
                c.content().equals(i.content())
                    ? TypedDecisionGate.Decision.DUPLICATE
                    : TypedDecisionGate.Decision.CONTRADICTS,
                0.99);
    var trusts = List.of("AUTHORITATIVE", "CORROBORATED", "REPORTED", "UNTRUSTED");
    var values = List.of("Alice", "Bob", "Carol");
    for (var seed = 0; seed < 150; seed++) {
      var random = new java.util.Random(seed);
      var gated = newStore();
      var plain = newStore();
      gated.typedDecisionGate(oracle, 0.7, 0.8);
      var ids = new ArrayList<String>();
      try {
        for (var step = 0; step < 10; step++) {
          var at = T0.plusSeconds(random.nextInt(1000));
          if (!ids.isEmpty() && random.nextInt(5) == 0) {
            var id = ids.get(random.nextInt(ids.size()));
            var retraction =
                InvalidationClaim.of(at, InvalidationReason.RETRACTED, "u", T0.plusSeconds(2000));
            for (var s : List.of(gated, plain)) {
              try {
                s.invalidate(JORDAN, id, retraction);
              } catch (RuntimeException ignored) {
                // already closed: the same on both stores
              }
            }
            continue;
          }
          var id = "r" + step;
          var record =
              claim(
                  JORDAN,
                  id,
                  values.get(random.nextInt(values.size())) + " owns project alpha.",
                  at,
                  Map.of(
                      com.integrallis.memory.api.provenance.Trust.TRUST_KEY,
                      trusts.get(random.nextInt(trusts.size()))));
          var v = new float[16];
          v[step % 16] = 1;
          var a =
              gated.admit(
                  record,
                  v,
                  AdmissionSettings.defaults(),
                  MemoryGovernor.none(),
                  at,
                  com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                      "test: writes the engine directly"));
          var b =
              plain.admit(
                  record,
                  v,
                  AdmissionSettings.defaults(),
                  MemoryGovernor.none(),
                  at,
                  com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                      "test: writes the engine directly"));
          assertThat(a.getClass())
              .as("seed %d step %d: gated %s, plain %s", seed, step, a, b)
              .isEqualTo(b.getClass());
          ids.add(id);
        }
        assertThat(openIds(gated)).as("seed %d", seed).isEqualTo(openIds(plain));
      } finally {
        gated.close();
        plain.close();
      }
    }
  }

  // ---- the quota is per writer, not per role ----

  @Test
  void changingTheAuthorityDoesNotBypassTheWritersQuota() {
    store.admissionQuota(new InMemoryAdmissionQuota(1));
    admit(claim(JORDAN, "j1", "Note one.", T0, Map.of(WriteAuthority.KEY, "AGENT")));

    assertThat(admit(claim(JORDAN, "j2", "Note two.", T0, Map.of(WriteAuthority.KEY, "HUMAN"))))
        .isInstanceOf(AdmissionDecision.Refused.class);
  }

  @Test
  void agentsShareTheirUsersCountUntilAgentIdentityIsCredentialBound() {
    // #475 review R2: an agentId is not authenticated yet (#458 S1), so a writer that rotated it
    // would be a fresh writer each time. Until then every agent in a segment counts as its user.
    store.admissionQuota(new InMemoryAdmissionQuota(1));
    var coder = MemoryScope.of("acme", "jordan").withAgent("coder");
    var planner = MemoryScope.of("acme", "jordan").withAgent("planner");
    admit(claim(coder, "c1", "Coder note.", T0, Map.of(WriteAuthority.KEY, "AGENT")));

    assertThat(
            admit(claim(planner, "p1", "Planner note.", T0, Map.of(WriteAuthority.KEY, "AGENT"))))
        .isInstanceOf(AdmissionDecision.Refused.class);
    assertThat(com.integrallis.memory.api.admission.AdmissionQuota.writerOf(planner))
        .isEqualTo("user:jordan");
  }

  @Test
  void anExactDuplicateIsNotCountedAgainstTheQuota() {
    store.admissionQuota(new InMemoryAdmissionQuota(1));
    var note = claim(JORDAN, "j1", "Note one.", T0);
    admit(note);
    // The same bytes again: nothing written, nothing counted.
    assertThat(admit(note)).isInstanceOf(AdmissionDecision.ExactDuplicate.class);
    assertThat(((InMemoryAdmissionQuota) store.admissionQuota()).count("user:jordan", JORDAN))
        .isEqualTo(1);
  }

  private MemoryStore newStore() {
    return new MemoryStore(
        new InMemoryDocumentStore(),
        new BruteForceVectorIndex(16),
        new Bm25TextIndex(),
        RetrievalSettings.defaults());
  }

  private static List<String> openIds(MemoryStore s) {
    return s.history(JORDAN, "project-alpha", "owner").stream()
        .filter(r -> r.validity().isOpenValidity() && r.validity().isCurrentRecord())
        .map(MemoryRecord::id)
        .sorted()
        .toList();
  }

  private static void await(CountDownLatch latch) {
    try {
      latch.await(10, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
