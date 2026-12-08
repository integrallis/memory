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

/**
 * Test entrypoint for {@link McpMemoryServerTest}. Delegates to {@link McpMemoryServer} over the
 * seeded fixture memory, plus one memory of alice's that a client bound to jordan must not reach
 * (#610); nothing may print to stdout, which is the protocol channel.
 */
public final class McpMemoryServerMain {

  /** Alice's memory: no client of a server bound to another user may read it. */
  static final String ALICE_SECRET = "Alice's door code is 4417.";

  private McpMemoryServerMain() {}

  public static void main(String[] args) {
    var tenant = args.length > 0 ? args[0] : "acme";
    var memory = ProjectionResourceFixture.seeded();
    var stored =
        new MemoryTools(memory, tenant)
            .tool("memory_store")
            .orElseThrow()
            .call(java.util.Map.of("text", ALICE_SECRET, "userId", "alice"));
    if (stored.startsWith("Not permitted") || stored.startsWith("Cannot")) {
      throw new IllegalStateException(stored);
    }
    var user = args.length > 1 ? args[1] : "jordan";
    if (args.length > 2 && args[2].equals("--read-only")) {
      // The bound user's scope attached read-only, so the catalog refuses a write as text.
      memory.attach(
          com.integrallis.memory.api.security.Principal.user(user, tenant),
          com.integrallis.memory.api.model.MemoryScope.of(tenant, user),
          com.integrallis.memory.api.security.AccessMode.READ_ONLY);
    }
    var server = new McpMemoryServer(memory, tenant, user);
    server.serveStdio();
  }
}
