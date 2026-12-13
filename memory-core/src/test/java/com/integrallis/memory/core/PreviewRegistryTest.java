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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class PreviewRegistryTest {
  private static final PreviewRegistry.Owner ALICE = new PreviewRegistry.Owner("acme", "alice");
  private static final PreviewRegistry.Owner BOB = new PreviewRegistry.Owner("acme", "bob");

  private static final class Time extends Clock {
    Instant now = Instant.parse("2026-12-01T00:00:00Z");

    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    public Clock withZone(ZoneId zone) {
      return this;
    }

    public Instant instant() {
      return now;
    }
  }

  @Test
  void quotasDoNotEvictPlansAndOwnersCannotConsumeEachOthersPreviews() {
    var registry = new PreviewRegistry<String>(new Time(), Duration.ofMinutes(10), 2, 1);
    registry.put("a", ALICE, "alice-plan");
    assertThatThrownBy(() -> registry.put("overflow", ALICE, "extra"))
        .isInstanceOf(PreviewRegistry.CapacityExceededException.class);
    assertThat(registry.get("a", BOB)).isNull();
    assertThat(registry.remove("a", BOB, "alice-plan")).isFalse();
    registry.put("b", BOB, "bob-plan");
    var otherTenant = new PreviewRegistry.Owner("globex", "alice");
    assertThatThrownBy(() -> registry.put("c", otherTenant, "other-tenant"))
        .isInstanceOf(PreviewRegistry.CapacityExceededException.class);
    assertThat(registry.remove("a", ALICE, "wrong-plan")).isFalse();
    assertThat(registry.remove("a", ALICE, "alice-plan")).isTrue();
    assertThat(registry.remove("a", ALICE, "alice-plan")).isFalse();
    registry.put("c", otherTenant, "other-tenant");
    assertThat(registry.get("c", ALICE)).isNull();
    assertThat(registry.get("b", BOB)).isEqualTo("bob-plan");
  }

  @Test
  void expiryAtTheBoundaryFreesCapacityAndPreventsAnAlreadyReadPlanFromBeingConsumed() {
    var time = new Time();
    var registry = new PreviewRegistry<String>(time, Duration.ofMinutes(10), 1, 1);
    registry.put("a", ALICE, "plan");
    var read = registry.get("a", ALICE);
    time.now = time.now.plus(Duration.ofMinutes(10));
    assertThat(registry.remove("a", ALICE, read)).isFalse();
    assertThat(registry.get("a", ALICE)).isNull();
    registry.put("b", BOB, "fresh");
    assertThat(registry.get("b", BOB)).isEqualTo("fresh");
  }

  @Test
  void simultaneousInsertionsCannotExceedTheOwnersLimit() throws Exception {
    var registry = new PreviewRegistry<String>(new Time(), Duration.ofMinutes(10), 50, 3);
    var start = new CountDownLatch(1);
    var accepted = new AtomicInteger();
    try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
      var attempts =
          IntStream.range(0, 30)
              .mapToObj(
                  i ->
                      threads.submit(
                          () -> {
                            start.await();
                            try {
                              registry.put("plan-" + i, ALICE, "value-" + i);
                              accepted.incrementAndGet();
                            } catch (PreviewRegistry.CapacityExceededException expected) {
                              // A refusal must not replace any already-retained plan.
                            }
                            return null;
                          }))
              .toList();
      start.countDown();
      for (var attempt : attempts) attempt.get();
    }
    assertThat(accepted.get()).isEqualTo(3);
    assertThat(IntStream.range(0, 30).filter(i -> registry.get("plan-" + i, ALICE) != null).count())
        .isEqualTo(3);
  }
}
