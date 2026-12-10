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
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.ServerParameters;
import io.modelcontextprotocol.client.transport.StdioClientTransport;
import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.spec.McpSchema;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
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

  private McpSyncClient connect(String... extra) {
    var java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
    var args =
        new java.util.ArrayList<String>(
            List.of(
                "--add-modules=jdk.incubator.vector",
                "-cp",
                System.getProperty("java.class.path"),
                McpMemoryServerMain.class.getName(),
                server.tenant(),
                "jordan"));
    args.addAll(List.of(extra));
    var parameters = ServerParameters.builder(java).args(args).build();
    var transport = new StdioClientTransport(parameters, McpJsonDefaults.getMapper());
    var client = McpClient.sync(transport).requestTimeout(Duration.ofSeconds(60)).build();
    client.initialize();
    return client;
  }

  /**
   * #610: the server acts for the one user it is bound to. A client lists only that user's
   * resources, a uri naming another user is not served, and a tool call naming another user is
   * refused in the tool's channel, so alice's memory is reached by no route.
   */
  @Test
  void aClientOfTheServerReachesOnlyTheUserItIsBoundTo() {
    try (var client = connect()) {
      assertThat(client.listResources().resources())
          .isNotEmpty()
          .allSatisfy(
              r -> assertThat(r.uri()).startsWith(MemoryResources.uriOf("acme", "jordan", "")));

      var aliceIndex = MemoryResources.uriOf("acme", "alice", "MEMORY.md");
      String served;
      try {
        var result = client.readResource(McpSchema.ReadResourceRequest.builder(aliceIndex).build());
        served = ((McpSchema.TextResourceContents) result.contents().getFirst()).text();
      } catch (RuntimeException refused) {
        served = "";
      }
      assertThat(served).doesNotContain(McpMemoryServerMain.ALICE_SECRET);

      var search =
          client.callTool(
              McpSchema.CallToolRequest.builder("memory_search")
                  .arguments(Map.of("query", "door code", "userId", "alice"))
                  .build());
      assertThat(search.isError()).isTrue();
      assertThat(((McpSchema.TextContent) search.content().getFirst()).text())
          .startsWith("Not permitted")
          .doesNotContain(McpMemoryServerMain.ALICE_SECRET);

      var store =
          client.callTool(
              McpSchema.CallToolRequest.builder("memory_store")
                  .arguments(Map.of("text", "Alice moved to Porto.", "userId", "alice"))
                  .build());
      assertThat(store.isError()).isTrue();
      assertThat(((McpSchema.TextContent) store.content().getFirst()).text())
          .startsWith("Not permitted");
    }
  }

  /**
   * A refusal the catalog answers as text ({@code Cannot do that: ...}) reaches the client as an
   * error result, as memory-mcp-server marks it: a client reading {@code isError} must not take a
   * denial for success.
   */
  @Test
  void aRefusalTheCatalogAnswersReachesTheClientAsAnError() {
    try (var client = connect()) {
      var refused =
          client.callTool(
              McpSchema.CallToolRequest.builder("memory_store")
                  .arguments(
                      Map.of("text", "Jordan likes tea.", "userId", "jordan", "scopes", "all"))
                  .build());
      assertThat(((McpSchema.TextContent) refused.content().getFirst()).text())
          .startsWith("Cannot do that");
      assertThat(refused.isError()).isTrue();

      var stored =
          client.callTool(
              McpSchema.CallToolRequest.builder("memory_store")
                  .arguments(Map.of("text", "Jordan likes tea.", "userId", "jordan"))
                  .build());
      assertThat(stored.isError()).isFalse();
    }
  }

  /**
   * A denial the catalog answers as text ({@code Not permitted: ...}, here a write to a scope
   * attached read-only, which {@code MemoryTools.guarded} turns into text) reaches the client as an
   * error result.
   */
  @Test
  void aDenialTheCatalogAnswersReachesTheClientAsAnError() {
    try (var client = connect("--read-only")) {
      var denied =
          client.callTool(
              McpSchema.CallToolRequest.builder("memory_store")
                  .arguments(Map.of("text", "Jordan now prefers aisle seats.", "userId", "jordan"))
                  .build());
      assertThat(((McpSchema.TextContent) denied.content().getFirst()).text())
          .as("the fixed refusal (#702), not the principal and scope")
          .isEqualTo(ToolAnswers.READ_ONLY);
      assertThat(denied.isError()).isTrue();
    }
  }

  @Test
  void aStockMcpClientListsToolsAndResourcesAndCompletesARoundTrip() {
    try (var client = connect()) {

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
