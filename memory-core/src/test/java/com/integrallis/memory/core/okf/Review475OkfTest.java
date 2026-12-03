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

import com.integrallis.memory.api.admission.TypedDecisionGate;
import com.integrallis.memory.core.MemoryStore;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Review of #475, R1: OkfImport asks the gate about draft.record() (mapped with Vouched.NONE) but
 * admits mapped.record() (mapped with the concept's history). The record id embeds a prefix of the
 * content hash, which covers the carried verifications, so when a changed re-import drops a
 * verification the two ids differ, preparedKey() misses, and the admission under the lock decides
 * by the rule: the gate was asked (a model call) and its answer silently discarded.
 */
class Review475OkfTest {

  @TempDir Path dir;
  private final MemoryStore store = OkfReimportTest.store();

  @AfterEach
  void tearDown() {
    store.close();
  }

  @Test
  void aChangedReimportThatDropsAVerificationUsesTheGatesAnswer() throws Exception {
    var fm = "type: identity\n" + OkfReimportTest.VERIFIED;
    OkfReimportTest.importAt(
        store,
        OkfReimportTest.write(dir.resolve("b"), fm, "Ana works in Lisbon."),
        OkfReimportTest.NOW);
    var asked = new AtomicInteger();
    store.typedDecisionGate(
        (c, i) -> {
          asked.incrementAndGet();
          return new TypedDecisionGate.Result(TypedDecisionGate.Decision.CONTRADICTS, 0.95);
        },
        0.7,
        0.8);

    OkfReimportTest.importAt(
        store,
        OkfReimportTest.write(dir.resolve("b"), fm, "Ana works in Porto."),
        OkfReimportTest.LATER);

    assertThat(asked.get()).as("the gate was asked").isPositive();
    assertThat(store.gateFallbacks()).as("and its answer was not discarded").isZero();
  }

  /** Control: the same re-import without a verification uses the answer. */
  @Test
  void controlWithoutVerification() throws Exception {
    var fm = "type: identity\n";
    OkfReimportTest.importAt(
        store,
        OkfReimportTest.write(dir.resolve("b"), fm, "Ana works in Lisbon."),
        OkfReimportTest.NOW);
    store.typedDecisionGate(
        (c, i) -> new TypedDecisionGate.Result(TypedDecisionGate.Decision.CONTRADICTS, 0.95),
        0.7,
        0.8);
    OkfReimportTest.importAt(
        store,
        OkfReimportTest.write(dir.resolve("b"), fm, "Ana works in Porto."),
        OkfReimportTest.LATER);
    assertThat(store.gateFallbacks()).isZero();
  }
}
