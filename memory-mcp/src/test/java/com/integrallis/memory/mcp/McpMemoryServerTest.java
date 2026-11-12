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

import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.transport.ServerParameters;
import io.modelcontextprotocol.client.transport.StdioClientTransport;
import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.spec.McpSchema;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * #46: a stock MCP client lists tools and resources and completes a store/recall round trip over
 * stdio from the server built with the same SDK.
 */
class McpMemoryServerTest {

  private final ProjectionResourceFixture.Server server = ProjectionResourceFixture.server();

  @AfterEach
  void tearDown() {
    server.close();
  }

  @Test
  void aStockMcpClientListsToolsAndResourcesAndCompletesARoundTrip() {
    var java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
    var parameters =
        ServerParameters.builder(java)
            .args(
                "--add-modules=jdk.incubator.vector",
                "-cp",
                System.getProperty("java.class.path"),
                McpMemoryServerMain.class.getName(),
                server.tenant())
            .build();
    var transport = new StdioClientTransport(parameters, McpJsonDefaults.getMapper());
    try (var client = McpClient.sync(transport).requestTimeout(Duration.ofSeconds(60)).build()) {
      client.initialize();

      // List tools — the memory tool catalog should be present.
      var tools = client.listTools().tools();
      assertThat(tools).extracting(McpSchema.Tool::name).contains("memory_store", "memory_search");

      // List resources — the projection should be visible.
      var resources = client.listResources().resources();
      assertThat(resources).extracting(McpSchema.Resource::name).contains("MEMORY.md", "log.md");

      // Store a memory through the tool.
      var storeResult =
          client.callTool(
              McpSchema.CallToolRequest.builder("memory_store")
                  .arguments(
                      Map.of(
                          "text", "Jordan prefers hot chocolate.",
                          "userId", "jordan"))
                  .build());
      assertThat(storeResult.content())
          .isNotEmpty()
          .anySatisfy(
              c -> assertThat(((McpSchema.TextContent) c).text()).containsIgnoringCase("stored"));

      // Search for it.
      var searchResult =
          client.callTool(
              McpSchema.CallToolRequest.builder("memory_search")
                  .arguments(Map.of("query", "hot chocolate", "userId", "jordan"))
                  .build());
      assertThat(searchResult.content())
          .isNotEmpty()
          .anySatisfy(
              c ->
                  assertThat(((McpSchema.TextContent) c).text())
                      .contains("Jordan prefers hot chocolate."));

      // Read the resource — should include the stored memory now.
      var index =
          client.readResource(
              McpSchema.ReadResourceRequest.builder(
                      MemoryResources.uriOf(server.tenant(), "jordan", "MEMORY.md"))
                  .build());
      var text = ((McpSchema.TextResourceContents) index.contents().getFirst()).text();
      assertThat(text).contains("Jordan prefers hot chocolate.");
    }
  }
}
