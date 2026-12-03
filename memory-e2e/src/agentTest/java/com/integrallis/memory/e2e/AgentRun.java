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

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Runs several {@link ScriptedAgent}s at once against one {@link RunningServer}, each on its own
 * virtual thread with its own HTTP client, and returns their transcripts by agent id. An agent that
 * throws or overruns fails the run with its id and the server's log tail.
 */
final class AgentRun {

  private AgentRun() {}

  static Map<String, ScriptedAgent.Transcript> concurrently(
      RunningServer server, List<ScriptedAgent> agents) {
    var futures = new LinkedHashMap<String, Future<ScriptedAgent.Transcript>>();
    try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
      for (var agent : agents) {
        var client = new ServerClient(server.client().base(), server.client().token());
        futures.put(agent.agentId, pool.submit(agent.on(client)));
      }
      var out = new LinkedHashMap<String, ScriptedAgent.Transcript>();
      var failures = new ArrayList<String>();
      for (var entry : futures.entrySet()) {
        try {
          out.put(entry.getKey(), entry.getValue().get(5, TimeUnit.MINUTES));
        } catch (ExecutionException e) {
          failures.add(entry.getKey() + ": " + e.getCause());
        } catch (TimeoutException e) {
          failures.add(entry.getKey() + ": did not finish within 5 minutes");
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw new AssertionError("interrupted waiting for " + entry.getKey(), e);
        }
      }
      if (!failures.isEmpty()) {
        throw new AssertionError(
            "agents failed:\n  " + String.join("\n  ", failures) + "\n" + server.describeLogs());
      }
      return out;
    }
  }
}
