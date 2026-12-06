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

import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.server.transport.StdioServerTransportProvider;
import io.modelcontextprotocol.spec.McpSchema;
import java.util.List;

/**
 * A stdio MCP server over {@link MemoryResources}, built with the official MCP Java SDK, for the
 * stock-client test (#17). Test code: the production binding of resources and tools to an MCP
 * server is #46's. Nothing may print to stdout, which is the protocol channel.
 */
public final class McpResourceServerMain {

  private McpResourceServerMain() {}

  public static void main(String[] args) throws InterruptedException {
    var memory = ProjectionResourceFixture.seeded();
    var resources = new MemoryResources(memory, "acme");
    var specs =
        resources.list("jordan").stream()
            .map(
                spec ->
                    new McpServerFeatures.SyncResourceSpecification(
                        McpSchema.Resource.builder(spec.uri(), spec.name())
                            .description(spec.description())
                            .mimeType(spec.mimeType())
                            .build(),
                        (exchange, request) ->
                            McpSchema.ReadResourceResult.builder(
                                    List.of(
                                        McpSchema.TextResourceContents.builder(
                                                request.uri(),
                                                resources
                                                    .read(request.uri(), "jordan", null)
                                                    .orElseThrow())
                                            .mimeType(spec.mimeType())
                                            .build()))
                                .build()))
            .toList();
    McpServer.sync(new StdioServerTransportProvider(McpJsonDefaults.getMapper()))
        .serverInfo("memory-resources-test", "0")
        .capabilities(McpSchema.ServerCapabilities.builder().resources(false, false).build())
        .resources(specs)
        .build();
    Thread.currentThread().join();
  }
}
