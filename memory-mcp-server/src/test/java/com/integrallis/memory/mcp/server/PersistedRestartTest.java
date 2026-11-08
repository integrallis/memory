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

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.mcp.MemoryTools;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * #217: what the MCP server persisted under {@code --data-dir} is served again after a restart. The
 * memory is opened by the server's own startup path ({@link McpMemoryServerMain#open}) and driven
 * through the tools it registers.
 */
class PersistedRestartTest {

  private static McpMemoryServerMain.Options options(Path dir) {
    return new McpMemoryServerMain.Options(
        "acme", "jordan", Optional.of(dir), McpMemoryServerMain.DEFAULT_EMBEDDER, false);
  }

  private static String call(MemoryTools tools, String tool, Map<String, Object> arguments) {
    return tools.tool(tool).orElseThrow().call(arguments);
  }

  private static Map<String, Object> store(String text) {
    return Map.of("text", text, "userId", "jordan");
  }

  @Test
  void aRestartedServerFindsWhatItStoredAndRefusesItAgain(@TempDir Path dir) {
    var text = "Jordan drinks tea.";
    try (var memory = McpMemoryServerMain.open(options(dir), FixtureServerMain.EMBEDDER)) {
      assertThat(call(new MemoryTools(memory, "acme"), "memory_store", store(text)))
          .startsWith("Stored memory mem-");
    }

    try (var memory = McpMemoryServerMain.open(options(dir), FixtureServerMain.EMBEDDER)) {
      var tools = new MemoryTools(memory, "acme");
      var found = call(tools, "memory_search", Map.of("query", text, "userId", "jordan"));
      var again = call(tools, "memory_store", store(text));
      org.assertj.core.api.SoftAssertions.assertSoftly(
          softly -> {
            softly.assertThat(found).as("search after restart").contains(text);
            softly
                .assertThat(again)
                .as("same store after restart")
                .startsWith("Already remembered");
          });
    }
  }
}
