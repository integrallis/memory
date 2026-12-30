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
package com.integrallis.memory.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.inference.ChatModel;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(15)
class InferenceBudgetTest {
  private static ChatModel model(java.util.function.Supplier<String> complete) {
    return new ChatModel() {
      public String id() {
        return "fixture";
      }

      public String complete(String system, String user, int cap) {
        return complete.get();
      }
    };
  }

  private static void await(CountDownLatch latch) {
    try {
      assertThat(latch.await(5, TimeUnit.SECONDS)).isTrue();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }

  private static void eventually(BooleanSupplier condition) throws InterruptedException {
    long until = System.nanoTime() + Duration.ofSeconds(5).toNanos();
    while (!condition.getAsBoolean() && System.nanoTime() < until) Thread.sleep(5);
    assertThat(condition.getAsBoolean()).isTrue();
  }

  @Test
  void allModelsShareTheBoundAndQueueRefusalDoesNotCallTheModel() throws Exception {
    var entered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var priority = new AtomicInteger();
    var calls = new AtomicInteger();
    try (var budget = new InferenceBudget(true, 1, 1);
        var callers = Executors.newVirtualThreadPerTaskExecutor()) {
      var first =
          budget.wrap(
              model(
                  () -> {
                    priority.set(Thread.currentThread().getPriority());
                    entered.countDown();
                    await(release);
                    return "first";
                  }));
      var second =
          budget.wrap(
              model(
                  () -> {
                    calls.incrementAndGet();
                    return "second";
                  }));
      var running = callers.submit(() -> first.complete("", "", 0));
      try {
        await(entered);
        var queued = callers.submit(() -> second.complete("", "", 0));
        eventually(() -> budget.queued() == 1);
        assertThat(budget.active()).isEqualTo(1);
        assertThatThrownBy(() -> second.complete("", "private input", 0))
            .isInstanceOf(InferenceBudget.Unavailable.class)
            .hasMessage("local generation capacity is full; retry later");
        assertThat(calls).hasValue(0);
        assertThat(budget.rejected()).isEqualTo(1);
        assertThat(priority.get()).isLessThan(Thread.NORM_PRIORITY);
        release.countDown();
        assertThat(running.get(5, TimeUnit.SECONDS)).isEqualTo("first");
        assertThat(queued.get(5, TimeUnit.SECONDS)).isEqualTo("second");
      } finally {
        release.countDown();
      }
    }
  }

  @Test
  void disabledBudgetAllowsConcurrentCallsAndCreatesNoQueue() throws Exception {
    var entered = new CountDownLatch(2);
    var release = new CountDownLatch(1);
    try (var budget = new InferenceBudget(false, 1, 0);
        var callers = Executors.newVirtualThreadPerTaskExecutor()) {
      var chat =
          budget.wrap(
              model(
                  () -> {
                    entered.countDown();
                    await(release);
                    return "ok";
                  }));
      var a = callers.submit(() -> chat.complete("", "", 0));
      var b = callers.submit(() -> chat.complete("", "", 0));
      try {
        await(entered);
        assertThat(budget.queued()).isZero();
      } finally {
        release.countDown();
      }
      assertThat(a.get(5, TimeUnit.SECONDS)).isEqualTo("ok");
      assertThat(b.get(5, TimeUnit.SECONDS)).isEqualTo("ok");
    }
  }

  @Test
  void cancellingAQueuedCallerFreesCapacityWithoutRunningItsPrompt() throws Exception {
    var entered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var calls = new AtomicInteger();
    try (var budget = new InferenceBudget(true, 1, 1);
        var callers = Executors.newVirtualThreadPerTaskExecutor()) {
      var first =
          budget.wrap(
              model(
                  () -> {
                    entered.countDown();
                    await(release);
                    return "ok";
                  }));
      var second =
          budget.wrap(
              model(
                  () -> {
                    calls.incrementAndGet();
                    return "ok";
                  }));
      var running = callers.submit(() -> first.complete("", "", 0));
      try {
        await(entered);
        var queued = callers.submit(() -> second.complete("", "", 0));
        eventually(() -> budget.queued() == 1);
        queued.cancel(true);
        eventually(() -> budget.queued() == 0);
        assertThat(calls).hasValue(0);
      } finally {
        release.countDown();
      }
      running.get(5, TimeUnit.SECONDS);
    }
  }

  @Test
  void preservesBatchDispatchMetadataAndTheOriginalFailure() {
    var failure = new IllegalArgumentException("fixture failure");
    var single = new AtomicInteger();
    var batch = new AtomicInteger();
    try (var budget = new InferenceBudget(true, 1, 1)) {
      var chat =
          budget.wrap(
              new ChatModel() {
                public String id() {
                  return "model";
                }

                public String route() {
                  return "route";
                }

                public int tokenCount(String text) {
                  return 7;
                }

                public String complete(String s, String u, int cap) {
                  single.incrementAndGet();
                  throw failure;
                }

                public List<String> completeBatch(String s, List<String> users, int cap) {
                  batch.incrementAndGet();
                  return List.of("a", "b");
                }
              });
      assertThat(chat.id()).isEqualTo("model");
      assertThat(chat.route()).isEqualTo("route");
      assertThat(chat.tokenCount("input")).isEqualTo(7);
      assertThat(chat.completeBatch("", List.of("one", "two"), 9)).containsExactly("a", "b");
      assertThat(batch).hasValue(1);
      assertThat(single).hasValue(0);
      assertThatThrownBy(() -> chat.complete("", "", 0)).isSameAs(failure);
    }
  }

  @Test
  void aCancelledCallerCannotCloseModelResourcesWhileItsKernelStillRuns() throws Exception {
    var entered = new CountDownLatch(1);
    var interrupted = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var closed = new AtomicInteger();
    // What the kernel saw when it returned, read by the test thread: an assertion inside the
    // kernel would throw into a caller future that is already cancelled, where nobody sees it.
    var closedWhenKernelReturned = new AtomicInteger(-1);
    var kernelReturned = new CountDownLatch(1);
    class NonInterruptibleModel implements ChatModel, AutoCloseable {
      public String id() {
        return "fixture";
      }

      public String complete(String system, String user, int cap) {
        entered.countDown();
        boolean done = false;
        while (!done) {
          try {
            done = release.await(5, TimeUnit.SECONDS);
          } catch (InterruptedException e) {
            interrupted.countDown();
          }
        }
        closedWhenKernelReturned.set(closed.get());
        kernelReturned.countDown();
        return "done";
      }

      public void close() {
        closed.incrementAndGet();
      }
    }
    try (var budget = new InferenceBudget(true, 1, 1);
        var callers = Executors.newVirtualThreadPerTaskExecutor()) {
      var shared = new NonInterruptibleModel();
      var chat = budget.wrap(shared);
      assertThat(budget.wrap(shared)).isSameAs(chat);
      var running = callers.submit(() -> chat.complete("", "", 0));
      try {
        await(entered);
        running.cancel(true);
        await(interrupted);
        var closing =
            callers.submit(
                () -> {
                  ((AutoCloseable) chat).close();
                  return null;
                });
        // While the kernel runs, close must wait for it: still pending after a bounded wait.
        assertThatThrownBy(() -> closing.get(500, TimeUnit.MILLISECONDS))
            .isInstanceOf(TimeoutException.class);
        assertThat(closing.isDone()).isFalse();
        assertThat(closed).hasValue(0);
        release.countDown();
        await(kernelReturned);
        closing.get(5, TimeUnit.SECONDS);
        assertThat(closedWhenKernelReturned).as("model closed under a running kernel").hasValue(0);
        assertThat(closed).hasValue(1);
        assertThatThrownBy(() -> chat.complete("", "", 0))
            .isInstanceOf(InferenceBudget.Unavailable.class);
      } finally {
        release.countDown();
      }
    }
  }

  @Test
  void invalidLimitsAreRefusedEvenWhenDisabled() {
    for (boolean enabled : List.of(true, false)) {
      for (int[] limits :
          List.of(new int[] {0, 1}, new int[] {65, 1}, new int[] {1, -1}, new int[] {1, 10001})) {
        assertThatThrownBy(() -> new InferenceBudget(enabled, limits[0], limits[1]))
            .isInstanceOf(IllegalArgumentException.class);
      }
    }
  }
}
