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
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The typed decision gate (#69) is a model call, so it must not run under the store's write lock:
 * while one admission waits on its classification, writes to other segments and reads proceed. The
 * answer is applied only if the incumbent it was asked about is still the one admission would ask
 * about, with the same content; otherwise the decision is re-run, a bounded number of times, and
 * then left to the (subject, predicate) rule.
 */
@Timeout(30)
class GateOutsideTheWriteLockTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final MemoryScope SAM = MemoryScope.of("acme", "sam");
  private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");

  private final ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
  private final MemoryStore store =
      new MemoryStore(
          new InMemoryDocumentStore(),
          new BruteForceVectorIndex(16),
          new Bm25TextIndex(),
          RetrievalSettings.defaults());
  private int axis;

  @AfterEach
  void tearDown() {
    pool.shutdownNow();
    store.close();
  }

  private AdmissionDecision admit(MemoryScope scope, String id, String text, Instant at) {
    var vector = new float[16];
    vector[axis++ % 16] = 1.0f;
    return store.admit(
        MemoryRecord.create(
            id,
            scope,
            MemoryType.SEMANTIC,
            text,
            Map.of("subject", "project-alpha", "predicate", "owner"),
            at),
        vector,
        AdmissionSettings.defaults(),
        MemoryGovernor.none(),
        at,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));
  }

  @Test
  void aPendingClassificationBlocksNeitherAnotherSegmentsWriteNorARead() throws Exception {
    var entered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    admit(JORDAN, "j1", "Alice owns project alpha.", T0);
    store.typedDecisionGate(
        (candidate, incumbent) -> {
          if (candidate.id().equals("j2")) {
            entered.countDown();
            await(release);
          }
          return new TypedDecisionGate.Result(TypedDecisionGate.Decision.NEW, 0.99);
        },
        0.7,
        0.8);

    var pending =
        CompletableFuture.supplyAsync(() -> admit(JORDAN, "j2", "Bob owns it.", T0), pool);
    assertThat(entered.await(5, TimeUnit.SECONDS)).as("the gate was consulted").isTrue();

    // While j2's classification is pending: a write to another segment, and a read.
    var other = CompletableFuture.supplyAsync(() -> admit(SAM, "s1", "Sam owns beta.", T0), pool);
    assertThat(other.get(5, TimeUnit.SECONDS)).isInstanceOf(AdmissionDecision.Admitted.class);
    var read = CompletableFuture.supplyAsync(() -> store.get(JORDAN, "j1"), pool);
    assertThat(read.get(5, TimeUnit.SECONDS)).isPresent();
    var history =
        CompletableFuture.supplyAsync(() -> store.history(JORDAN, "project-alpha", "owner"), pool);
    assertThat(history.get(5, TimeUnit.SECONDS)).extracting(MemoryRecord::id).containsExactly("j1");

    release.countDown();
    assertThat(pending.get(5, TimeUnit.SECONDS)).isInstanceOf(AdmissionDecision.Admitted.class);
  }

  @Test
  void anAnswerAboutAnIncumbentThatChangedMeanwhileIsReRun() throws Exception {
    var entered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var asked = new java.util.concurrent.ConcurrentLinkedQueue<String>();
    admit(JORDAN, "j1", "Alice owns project alpha.", T0);
    store.typedDecisionGate(
        (candidate, incumbent) -> {
          if (candidate.id().equals("j3")) {
            asked.add(incumbent.id());
            if (asked.size() == 1) {
              entered.countDown();
              await(release);
            }
            return new TypedDecisionGate.Result(TypedDecisionGate.Decision.NEW, 0.99);
          }
          return new TypedDecisionGate.Result(TypedDecisionGate.Decision.CONTRADICTS, 0.99);
        },
        0.7,
        0.8);

    var pending =
        CompletableFuture.supplyAsync(
            () -> admit(JORDAN, "j3", "Carol also owns it.", T0.plusSeconds(20)), pool);
    assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
    // Meanwhile j2 supersedes j1: the incumbent j3 was asked about is no longer current.
    assertThat(admit(JORDAN, "j2", "Bob owns project alpha.", T0.plusSeconds(10)))
        .isInstanceOf(AdmissionDecision.Contradicts.class);
    release.countDown();

    assertThat(pending.get(5, TimeUnit.SECONDS)).isInstanceOf(AdmissionDecision.Admitted.class);
    assertThat(asked).containsExactly("j1", "j2");
    assertThat(store.gateReRuns()).isEqualTo(1);
    assertThat(store.gateFallbacks()).isZero();
  }

  @Test
  void anIncumbentThatKeepsChangingFallsBackToTheSubjectPredicateRule() throws Exception {
    var noise = new AtomicInteger();
    var calls = new AtomicInteger();
    admit(JORDAN, "j1", "Alice owns project alpha.", T0);
    store.typedDecisionGate(
        (candidate, incumbent) -> {
          if (candidate.id().equals("target")) {
            calls.incrementAndGet();
            // Every classification of the target sees the incumbent replaced before it lands.
            var n = noise.incrementAndGet();
            join(
                CompletableFuture.supplyAsync(
                    () ->
                        admit(
                            JORDAN,
                            "noise-" + n,
                            "Owner number " + n + " owns project alpha.",
                            T0.plusSeconds(n)),
                    pool));
            return new TypedDecisionGate.Result(TypedDecisionGate.Decision.NEW, 0.99);
          }
          return new TypedDecisionGate.Result(TypedDecisionGate.Decision.CONTRADICTS, 0.99);
        },
        0.7,
        0.8);

    var decision = admit(JORDAN, "target", "Dana owns project alpha.", T0.plusSeconds(100));

    assertThat(calls.get()).isEqualTo(MemoryStore.MAX_GATE_ATTEMPTS);
    assertThat(store.gateFallbacks()).isEqualTo(1);
    // The gate said NEW every time and was never applied: the (s,p) rule superseded.
    assertThat(decision).isInstanceOf(AdmissionDecision.Contradicts.class);
  }

  private static void await(CountDownLatch latch) {
    try {
      latch.await(10, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }

  private static <T> T join(CompletableFuture<T> future) {
    try {
      return future.get(10, TimeUnit.SECONDS);
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }
}
