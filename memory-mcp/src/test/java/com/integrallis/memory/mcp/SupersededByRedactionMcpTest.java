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
package com.integrallis.memory.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.IsolationPolicy;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.facade.Memory;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * #493 over MCP: the projection resources and the tools an isolated agent reads never name another
 * agent's private record, though a record the agent may read was superseded by it. The user's claim
 * U is superseded by the planner's private P; the coder reads every projection file and searches,
 * and P's id is in none of it.
 */
class SupersededByRedactionMcpTest {

  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var vector = new float[8];
          vector[Math.floorMod(text.hashCode(), 8)] = 1;
          return vector;
        }

        @Override
        public int dimension() {
          return 8;
        }
      };

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");

  private static MemoryRecord claim(String id, MemoryScope scope, String text, String authority) {
    return MemoryRecord.create(
        id,
        scope,
        "semantic",
        text,
        Map.of("subject", "release train", "predicate", "departs on", "authority", authority),
        Instant.now());
  }

  @Test
  void anIsolatedAgentsResourcesAndToolsNeverNameThePrivateRecordThatSupersededAReadableOne() {
    try (var memory = Memory.builder().embedder(EMBEDDER).build()) {
      memory.secured().isolation(new IsolationPolicy(false, false, true, List.of()));
      memory.remember(
          Principal.user("jordan", "acme"),
          claim("u-claim", JORDAN, "The release train departs on Tuesday.", "HUMAN"));
      memory.remember(
          Principal.agent("planner", "acme", "jordan"),
          claim(
              "p-private",
              JORDAN.withAgent("planner"),
              "The release train departs on Thursday.",
              "AGENT"));
      assertThat(memory.engine().get(JORDAN, "u-claim").orElseThrow().metadata())
          .as("the fixture: U is superseded by P")
          .containsEntry("supersededBy", "p-private");

      var resources = new MemoryResources(memory, "acme");
      var files = resources.list("jordan", "coder");
      assertThat(files).as("the coder sees U's history file").isNotEmpty();
      var leaks = new java.util.TreeSet<String>();
      for (var file : files) {
        var text = resources.read(file.uri(), "jordan", "coder").orElse("");
        if (text.contains("p-private")) {
          leaks.add(file.name());
        }
      }
      var tools = new MemoryTools(memory, "acme");
      var args = new HashMap<String, Object>();
      args.put("userId", "jordan");
      args.put("agentId", "coder");
      args.put("memoryId", "u-claim");
      var got = tools.tool("memory_get").orElseThrow().call(args);
      if (got.contains("p-private")) {
        leaks.add("memory_get");
      }
      assertThat(leaks).as("MCP reads naming the planner's private record").isEmpty();
    }
  }
}
