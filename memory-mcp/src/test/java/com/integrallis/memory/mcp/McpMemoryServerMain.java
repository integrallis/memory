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
 * seeded fixture memory; nothing may print to stdout, which is the protocol channel.
 */
public final class McpMemoryServerMain {

  private McpMemoryServerMain() {}

  public static void main(String[] args) {
    var tenant = args.length > 0 ? args[0] : "acme";
    var memory = ProjectionResourceFixture.seeded();
    var server = new McpMemoryServer(memory, tenant);
    server.serveStdio();
  }
}
