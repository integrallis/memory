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

import io.modelcontextprotocol.spec.McpSchema;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Review of #477 (#471, #237): the stdio MCP server once stripped every argument a tool does not
 * declare before calling it, so the catalog's "does not take [scopes]" refusal could never fire on
 * that transport. The argument must reach the tool.
 */
class McpUndeclaredArgumentsTest {

  private static String text(McpSchema.CallToolResult result) {
    return ((McpSchema.TextContent) result.content().getFirst()).text();
  }

  @Test
  void anUndeclaredArgumentReachesTheToolSoItCanBeRefused() throws Exception {
    var spec =
        new MemoryToolSpec(
            "memory_search",
            "search",
            List.of(MemoryToolSpec.Parameter.required("query", "string", "q")),
            args -> String.valueOf(new java.util.TreeSet<>(args.keySet())));

    // By reflection, so this compiles (and fails) against the build that filtered arguments.
    var call =
        McpMemoryServer.class.getDeclaredMethod(
            "callTool", MemoryToolSpec.class, Map.class, String.class);
    call.setAccessible(true);
    var result =
        (McpSchema.CallToolResult)
            call.invoke(null, spec, Map.of("query", "tea", "scopes", "all"), "jordan");

    assertThat(text(result)).isEqualTo("[query, scopes]");
  }
}
