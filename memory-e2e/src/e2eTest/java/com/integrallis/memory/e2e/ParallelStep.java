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
 * replaced by 1..N, so twenty-five concurrent writes are one line. Every sub-step is started behind
 * one gate and released together; the step waits for all of them and fails listing every sub-step
 * that failed, numbered in expansion order, rather than stopping at the first.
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
      node.properties().forEach(e -> copy.set(e.getKey(), withIndex(e.getValue(), index)));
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
    var failures = new String[tasks.size()];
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
                    } catch (AssertionError | RuntimeException e) {
                      failures[index] = String.valueOf(e.getMessage());
                    } catch (InterruptedException e) {
                      Thread.currentThread().interrupt();
                      failures[index] = "interrupted";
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
    for (var n = 0; n < failures.length; n++) {
      if (failures[n] != null) {
        failed.add("sub-step " + (n + 1) + ": " + failures[n]);
      }
    }
    if (!failed.isEmpty()) {
      throw new AssertionError(
          failed.size()
              + " of "
              + tasks.size()
              + " parallel sub-steps failed:\n  "
              + String.join("\n  ", failed));
    }
  }
}
