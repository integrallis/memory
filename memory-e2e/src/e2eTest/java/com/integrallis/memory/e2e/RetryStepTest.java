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

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * The runner's {@code retry} option (review of #525): a step whose expectations wait on background
 * work (an erasure's purge pass) is run again until they hold or its time runs out.
 */
class RetryStepTest {

  @Test
  void aStepIsRunAgainUntilItsExpectationsHold() {
    var attempts = new AtomicInteger();
    ScenarioRunner.retrying(
        Duration.ofSeconds(5),
        Duration.ofMillis(1),
        () -> {
          if (attempts.incrementAndGet() < 3) {
            throw new AssertionError("PENDING");
          }
        });
    assertThat(attempts).hasValue(3);
  }

  @Test
  void theLastFailureIsReportedWhenTheTimeRunsOut() {
    var attempts = new AtomicInteger();
    assertThatThrownBy(
            () ->
                ScenarioRunner.retrying(
                    Duration.ofMillis(50),
                    Duration.ofMillis(1),
                    () -> {
                      throw new AssertionError("attempt " + attempts.incrementAndGet());
                    }))
        .isInstanceOf(AssertionError.class)
        .hasMessage("attempt " + attempts.get());
    assertThat(attempts.get()).isGreaterThan(1);
  }

  @Test
  void theOptionIsReadAsAnIsoDuration() throws Exception {
    var step = ServerClient.JSON.readTree("{\"retry\": {\"within\": \"PT45S\"}}");
    assertThat(ScenarioRunner.retryWithin(step)).contains(Duration.ofSeconds(45));
    assertThat(ScenarioRunner.retryWithin(ServerClient.JSON.readTree("{}"))).isEmpty();
  }
}
