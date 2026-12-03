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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.TextNode;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;

/**
 * The {@code parallel} step: {@code parallel: {repeat: N, steps: [...]}} runs its sub-steps at the
 * same time against the same server, each an ordinary step with its own {@code expect} and {@code
 * save}. {@code repeat} (default 1) runs every sub-step N times, with {@code ${i}} in its strings
 * replaced by 1..N (in {@code save} names too), so twenty-five concurrent writes are one line. A
 * repeated sub-step that saves must put {@code ${i}} in each name it saves under, so no two repeats
 * race for one variable. Every sub-step is started behind one gate and released together; the step
 * waits for all of them and fails listing every sub-step that failed, numbered in expansion order,
 * rather than stopping at the first. Any throwable a sub-step raises is a failure, never a pass.
 */
final class ParallelStep {

  private ParallelStep() {}

  /** The sub-steps, expanded by {@code repeat}: for i in 1..N, every sub-step in order. */
  static List<JsonNode> expand(JsonNode args) {
    var steps = args.path("steps");
    if (!steps.isArray() || steps.isEmpty()) {
      throw new IllegalArgumentException("a parallel step names its sub-steps as steps: [...]");
    }
    var repeat = args.path("repeat").asInt(1);
    if (repeat < 1) {
      throw new IllegalArgumentException("parallel.repeat must be 1 or more: " + repeat);
    }
    if (repeat > 1) {
      for (var step : steps) {
        step.path("save")
            .fieldNames()
            .forEachRemaining(
                name -> {
                  if (!name.contains("${i}")) {
                    throw new IllegalArgumentException(
                        "a repeated parallel sub-step saves '"
                            + name
                            + "' from every repeat into one variable; put ${i} in the name");
                  }
                });
      }
    }
    var out = new ArrayList<JsonNode>();
    for (var i = 1; i <= repeat; i++) {
      for (var step : steps) {
        out.add(withIndex(step, Integer.toString(i)));
      }
    }
    return List.copyOf(out);
  }

  private static JsonNode withIndex(JsonNode node, String index) {
    if (node.isTextual()) {
      return TextNode.valueOf(node.asText().replace("${i}", index));
    }
    if (node.isObject()) {
      var copy = JsonNodeFactory.instance.objectNode();
      node.properties()
          .forEach(
              e -> copy.set(e.getKey().replace("${i}", index), withIndex(e.getValue(), index)));
      return copy;
    }
    if (node.isArray()) {
      var copy = JsonNodeFactory.instance.arrayNode();
      node.forEach(each -> copy.add(withIndex(each, index)));
      return copy;
    }
    return node;
  }

  /**
   * Runs every task on its own virtual thread, all released together, and waits for them.
   *
   * @throws AssertionError naming every task that failed, by its 1-based number
   */
  static void run(List<Runnable> tasks) {
    var gate = new CountDownLatch(1);
    var failures = new Throwable[tasks.size()];
    var threads = new ArrayList<Thread>(tasks.size());
    for (var n = 0; n < tasks.size(); n++) {
      var index = n;
      var task = tasks.get(n);
      threads.add(
          Thread.ofVirtual()
              .start(
                  () -> {
                    try {
                      gate.await();
                      task.run();
                    } catch (
                        Throwable e) { // every throwable, Errors included, is a failed sub-step
                      if (e instanceof InterruptedException) {
                        Thread.currentThread().interrupt();
                      }
                      failures[index] = e;
                    }
                  }));
    }
    gate.countDown();
    for (var thread : threads) {
      try {
        thread.join();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new AssertionError("interrupted waiting for parallel sub-steps", e);
      }
    }
    var failed = new ArrayList<String>();
    var thrown = new ArrayList<Throwable>();
    for (var n = 0; n < failures.length; n++) {
      if (failures[n] != null) {
        failed.add("sub-step " + (n + 1) + ": " + describe(failures[n]));
        thrown.add(failures[n]);
      }
    }
    if (!failed.isEmpty()) {
      throw new Failed(
          failed.size()
              + " of "
              + tasks.size()
              + " parallel sub-steps failed:\n  "
              + String.join("\n  ", failed),
          thrown);
    }
  }

  /** An assertion's own message; any other throwable named by its type as well. */
  private static String describe(Throwable failure) {
    return failure instanceof AssertionError
        ? String.valueOf(failure.getMessage())
        : failure.getClass().getName() + ": " + failure.getMessage();
  }

  /** A parallel step with failed sub-steps, each failure kept for its outcome. */
  static final class Failed extends AssertionError {

    private static final long serialVersionUID = 1L;

    private final transient List<Throwable> failures;

    Failed(String message, List<Throwable> failures) {
      super(message);
      this.failures = List.copyOf(failures);
    }

    List<Throwable> failures() {
      return failures;
    }
  }
}
