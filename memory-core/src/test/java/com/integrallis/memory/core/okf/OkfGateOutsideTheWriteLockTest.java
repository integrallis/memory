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
package com.integrallis.memory.core.okf;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.admission.AdmissionDecision;
import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.MemoryGovernor;
import com.integrallis.memory.api.admission.TypedDecisionGate;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.core.MemoryStore;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * The OKF re-import route (#367) reads, compares, admits and supersedes under the store's write
 * lock. With the typed decision gate on (#69), its classification is asked before that lock is
 * taken, so another segment's write proceeds while it is pending (#456 review D5).
 */
@Timeout(30)
class OkfGateOutsideTheWriteLockTest {

  /** One virtual thread per task: the common pool can be a single worker on CI. */
  private static final java.util.concurrent.Executor VIRTUAL =
      task -> Thread.ofVirtual().start(task);

  @TempDir Path dir;
  private final MemoryStore store = OkfReimportTest.store();

  @AfterEach
  void tearDown() {
    store.close();
  }

  @Test
  void aReimportsClassificationDoesNotHoldTheWriteLock() throws Exception {
    var bundle =
        OkfReimportTest.write(dir.resolve("b"), "type: identity\n", "Ana works in Lisbon.");
    OkfReimportTest.importAt(store, bundle, OkfReimportTest.NOW);
    var entered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    store.typedDecisionGate(
        (c, i) -> {
          entered.countDown();
          try {
            release.await(10, TimeUnit.SECONDS);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
          return new TypedDecisionGate.Result(TypedDecisionGate.Decision.CONTRADICTS, 0.95);
        },
        0.7,
        0.8);
    OkfReimportTest.write(dir.resolve("b"), "type: identity\n", "Ana works in Porto.");

    var pending =
        CompletableFuture.supplyAsync(
            () -> OkfReimportTest.importAt(store, bundle, OkfReimportTest.LATER), VIRTUAL);
    assertThat(entered.await(5, TimeUnit.SECONDS)).as("the gate was consulted").isTrue();
    var other =
        CompletableFuture.supplyAsync(
            () ->
                store.admit(
                    MemoryRecord.create(
                        "s1",
                        MemoryScope.of("acme", "sam"),
                        MemoryType.SEMANTIC,
                        "Sam owns beta.",
                        Map.of(),
                        OkfReimportTest.NOW),
                    new float[] {1, 0, 0, 0, 0, 0, 0, 0},
                    AdmissionSettings.defaults(),
                    MemoryGovernor.none(),
                    OkfReimportTest.NOW,
                    com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                        "test: writes the engine directly")),
            VIRTUAL);
    assertThat(other.get(5, TimeUnit.SECONDS)).isInstanceOf(AdmissionDecision.Admitted.class);
    release.countDown();
    assertThat(pending.get(5, TimeUnit.SECONDS).items()).hasSize(1);
    assertThat(OkfReimportTest.onlyCurrent(store).content()).isEqualTo("Ana works in Porto.");
    // The answer asked before the lock is the one the admission used (#475 review R1).
    assertThat(store.gateAnswersUsed()).isEqualTo(1);
    assertThat(store.gateFallbacks()).isZero();
  }
}
