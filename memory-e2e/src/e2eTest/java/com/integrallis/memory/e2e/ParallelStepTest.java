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
package com.integrallis.memory.e2e;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * The {@code parallel} step's plumbing without a server: how {@code repeat} expands its sub-steps,
 * that the sub-steps really run at the same time, and that every sub-step's failure is reported,
 * each under its own number, instead of the first one hiding the rest.
 */
class ParallelStepTest {

  @Test
  void repeatExpandsEverySubStepNTimesWithItsIndex() throws Exception {
    var args =
        ServerClient.JSON.readTree(
            "{\"repeat\": 2, \"steps\": ["
                + "{\"remember\": {\"userId\": \"ch-a\", \"text\": \"a ${i}\"}, \"expect\": {\"status\": 201}},"
                + "{\"remember\": {\"userId\": \"ch-b\", \"text\": \"b ${i} and ${i}\"}}]}");

    var steps = ParallelStep.expand(args);

    assertThat(steps).hasSize(4);
    assertThat(steps.get(0).path("remember").path("text").asText()).isEqualTo("a 1");
    assertThat(steps.get(1).path("remember").path("text").asText()).isEqualTo("b 1 and 1");
    assertThat(steps.get(2).path("remember").path("text").asText()).isEqualTo("a 2");
    assertThat(steps.get(3).path("remember").path("text").asText()).isEqualTo("b 2 and 2");
    assertThat(steps.get(2).path("expect").path("status").asInt()).isEqualTo(201);
  }

  @Test
  void withoutRepeatTheSubStepsRunOnce() throws Exception {
    var args = ServerClient.JSON.readTree("{\"steps\": [{\"config\": {}}, {\"config\": {}}]}");

    assertThat(ParallelStep.expand(args)).hasSize(2);
  }

  @Test
  void aParallelStepNamesItsSubSteps() throws Exception {
    assertThatThrownBy(() -> ParallelStep.expand(ServerClient.JSON.readTree("{\"repeat\": 3}")))
        .hasMessageContaining("steps");
  }

  @Test
  void theSubStepsRunAtTheSameTime() {
    // Every task waits for all the others at a barrier: run one after another, the first would
    // time out at the barrier instead of passing it.
    var count = 8;
    var barrier = new CyclicBarrier(count);
    var passed = new AtomicInteger();
    var tasks = new ArrayList<Runnable>();
    for (var i = 0; i < count; i++) {
      tasks.add(
          () -> {
            try {
              barrier.await(10, TimeUnit.SECONDS);
              passed.incrementAndGet();
            } catch (Exception e) {
              throw new AssertionError("not concurrent: " + e, e);
            }
          });
    }

    ParallelStep.run(tasks);

    assertThat(passed).hasValue(count);
  }

  @Test
  void everySubStepFailureIsReportedUnderItsNumber() {
    List<Runnable> tasks =
        List.of(
            () -> {},
            () -> {
              throw new AssertionError("status 500, expected 201");
            },
            () -> {
              throw new IllegalStateException("cannot save id");
            });

    assertThatThrownBy(() -> ParallelStep.run(tasks))
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining("2 of 3 parallel sub-steps failed")
        .hasMessageContaining("sub-step 2: status 500, expected 201")
        .hasMessageContaining("sub-step 3: java.lang.IllegalStateException: cannot save id");
  }
}
