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
package com.integrallis.memory.mcp.server;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.temporal.ResourceDescriptor;
import com.integrallis.memory.api.temporal.StructuredGuardContract;
import com.integrallis.memory.core.codec.StructuredCodec;
import com.integrallis.memory.facade.GuardedJournal;
import com.integrallis.memory.facade.GuardedMemorySession;
import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.mcp.GuardedMemoryTools;
import com.integrallis.memory.mcp.MemoryTools;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The production startup path ({@link McpMemoryServerMain#start}) over a seeded in-memory store and
 * a toy embedder, so the stock-client tests run without model weights. The guarded tools are added
 * the way a host adds them: bound to their principal, scope and resource before registration.
 */
public final class FixtureServerMain {

  static final ResourceDescriptor DB = new ResourceDescriptor("north", "db", "prod", "owner");
  static final ResourceDescriptor WEB = new ResourceDescriptor("north", "web", "prod", "owner");

  static final String MALLORY_SECRET = "Mallory's locker code is 4417.";

  static final String SESSION = "trip-planning";
  static final String SESSION_TURN = "Jordan is planning the Lisbon trip.";
  static final String MALLORY_SESSION_TURN = "Mallory is booking the Oslo flight.";

  static final Embedder EMBEDDER =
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

  private FixtureServerMain() {}

  public static void main(String[] args) throws InterruptedException {
    var options = McpMemoryServerMain.Options.parse(args);
    var memory = seeded();
    McpMemoryServerMain.serve(options, memory, guarded().specs(), System.in, System.out, () -> {});
    System.exit(0);
  }

  static Memory seeded() {
    var memory = Memory.builder().embedder(EMBEDDER).build();
    var tools = new MemoryTools(memory, "acme");
    for (var text :
        new String[] {"Jordan prefers window seats.", "Jordan's team ships on Tuesdays."}) {
      var answer =
          tools.tool("memory_store").orElseThrow().call(Map.of("text", text, "userId", "jordan"));
      if (answer.startsWith("Not permitted") || answer.startsWith("Cannot")) {
        throw new IllegalStateException(answer);
      }
    }
    // A working-memory session of jordan's, which a read-only server must neither extend nor clear
    // (#157).
    var turn =
        tools
            .tool("working_memory_add")
            .orElseThrow()
            .call(Map.of("sessionId", SESSION, "userId", "jordan", "content", SESSION_TURN));
    if (turn.startsWith("Not permitted") || turn.startsWith("Cannot")) {
      throw new IllegalStateException(turn);
    }
    // Mallory's own session, which no call through a server acting for jordan can reach: the
    // binding refuses a call naming mallory, and a call naming jordan addresses jordan's sessions.
    var malloryTurn =
        tools
            .tool("working_memory_add")
            .orElseThrow()
            .call(Map.of("sessionId", "s-m", "userId", "mallory", "content", MALLORY_SESSION_TURN));
    if (malloryTurn.startsWith("Not permitted") || malloryTurn.startsWith("Cannot")) {
      throw new IllegalStateException(malloryTurn);
    }
    // Another user's memory in the same store, which a server acting for jordan must never serve.
    var answer =
        tools
            .tool("memory_store")
            .orElseThrow()
            .call(Map.of("text", MALLORY_SECRET, "userId", "mallory"));
    if (answer.startsWith("Not permitted") || answer.startsWith("Cannot")) {
      throw new IllegalStateException(answer);
    }
    return memory;
  }

  static GuardedMemoryTools guarded() {
    var policies =
        Map.<String, Object>of(
            "db",
            Map.of(
                "writers",
                List.of("owner"),
                "resolvers",
                List.of("reviewer"),
                "cardinality",
                "one"),
            "web",
            Map.of("writers", List.of("owner"), "cardinality", "one"));
    var contract =
        new StructuredGuardContract(
            "cantor-guard-contract-v1",
            "catalog",
            LocalDate.of(2026, 1, 1),
            Set.of("owner", "reviewer"),
            Map.of("db", DB, "web", WEB));
    var journal = new GuardedJournal(new InMemoryDocumentStore(), policies, contract);
    var session =
        new GuardedMemorySession(
            MemoryScope.of("tenant", "subject"), journal, text -> new float[] {1, 0});
    return new GuardedMemoryTools(
        session,
        Principal.agent("owner", "tenant", "subject"),
        "catalog",
        DB,
        StructuredCodec::encode);
  }
}
