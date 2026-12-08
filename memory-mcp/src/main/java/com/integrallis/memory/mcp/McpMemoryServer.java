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

import com.integrallis.memory.facade.Memory;
import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.server.McpSyncServer;
import io.modelcontextprotocol.server.transport.StdioServerTransportProvider;
import io.modelcontextprotocol.spec.McpSchema;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * #46: a runnable MCP server exposing the memory tool catalog and projection resources.
 *
 * <p>Built with the official MCP Java SDK. Each tool call is translated to a {@link MemoryToolSpec}
 * invocation and each resource read to a {@link MemoryResources} lookup. Denied calls answer in the
 * tool's channel, never as a transport error.
 *
 * <p>One server acts for one user of one tenant (#610). It registers only that user's resources,
 * reads each as that user, and refuses a tool call whose {@code userId} names anyone else, so no
 * client of the process reaches another user's memory by any route.
 */
public final class McpMemoryServer {

  private final Memory memory;
  private final String tenant;
  private final String user;

  /** A server acting for {@code user} in {@code tenant}. */
  public McpMemoryServer(Memory memory, String tenant, String user) {
    this.memory = Objects.requireNonNull(memory, "memory");
    this.tenant = Objects.requireNonNull(tenant, "tenant");
    this.user = Objects.requireNonNull(user, "user");
  }

  /**
   * Builds a synchronous MCP server listening on stdio. Nothing may print to stdout, which is the
   * protocol channel. Blocks forever.
   */
  public void serveStdio() {
    var tools = new MemoryTools(memory, tenant);
    var resources = new MemoryResources(memory, tenant);

    var toolSpecs = new ArrayList<McpServerFeatures.SyncToolSpecification>();
    for (var spec : tools.specs()) {
      var schema = toolSchema(spec);
      toolSpecs.add(
          new McpServerFeatures.SyncToolSpecification(
              McpSchema.Tool.builder(spec.name(), schema).description(spec.description()).build(),
              (exchange, request) -> callTool(spec, request.arguments(), user)));
    }

    var resourceSpecs = new ArrayList<McpServerFeatures.SyncResourceSpecification>();
    for (var spec : resources.list(user)) {
      resourceSpecs.add(
          new McpServerFeatures.SyncResourceSpecification(
              McpSchema.Resource.builder(spec.uri(), spec.name())
                  .description(spec.description())
                  .mimeType(spec.mimeType())
                  .build(),
              (exchange, request) -> {
                // Reads only as the bound user, whatever user the uri names (#610).
                var text = resources.read(request.uri(), user, null).orElse("Not found");
                return McpSchema.ReadResourceResult.builder(
                        List.of(
                            McpSchema.TextResourceContents.builder(request.uri(), text)
                                .mimeType(spec.mimeType())
                                .build()))
                    .build();
              }));
    }

    McpSyncServer server =
        io.modelcontextprotocol.server.McpServer.sync(
                new StdioServerTransportProvider(McpJsonDefaults.getMapper()))
            .serverInfo("memory-mcp", "0")
            .capabilities(
                McpSchema.ServerCapabilities.builder().tools(true).resources(false, false).build())
            .tools(toolSpecs)
            .resources(resourceSpecs)
            .build();

    try {
      Thread.currentThread().join();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } finally {
      server.close();
    }
  }

  private static Map<String, Object> toolSchema(MemoryToolSpec spec) {
    var properties = new LinkedHashMap<String, Object>();
    var required = new ArrayList<String>();
    for (var param : spec.parameters()) {
      properties.put(
          param.name(), Map.of("type", jsonType(param.type()), "description", param.description()));
      if (param.required()) {
        required.add(param.name());
      }
    }
    var schema = new LinkedHashMap<String, Object>();
    schema.put("type", "object");
    schema.put("properties", properties);
    if (!required.isEmpty()) {
      schema.put("required", required);
    }
    return schema;
  }

  private static String jsonType(String memoryType) {
    return switch (memoryType) {
      case "integer" -> "integer";
      case "array" -> "array";
      case "boolean" -> "boolean";
      default -> "string";
    };
  }

  /**
   * Calls a tool with the arguments exactly as the client sent them (#471, #237): an argument the
   * tool does not declare reaches it, and the catalog's own check ({@code
   * MemoryTools.declaredArgumentsOnly}) refuses it by name. Filtering here once dropped it
   * silently, so the agent was answered as though it had applied. A JSON null is an absent
   * argument. A call whose {@code userId} names anyone but {@code user} is refused before it runs
   * (#610), as an error result in the tool's channel. A refusal the tool answers, and any failure
   * it throws, are error results too, worded by {@link ToolAnswers} as memory-mcp-server words
   * them.
   */
  static McpSchema.CallToolResult callTool(
      MemoryToolSpec spec, Map<String, Object> raw, String user) {
    var arguments = new LinkedHashMap<String, Object>();
    if (raw != null) {
      raw.forEach(
          (key, value) -> {
            if (value != null) {
              arguments.put(key, value);
            }
          });
    }
    var named = arguments.get("userId");
    if (named != null && !user.equals(String.valueOf(named))) {
      return resultOf(
          ToolAnswers.NOT_PERMITTED + "this server acts for user " + user + ", not " + named, true);
    }
    try {
      var answer = spec.call(arguments);
      return resultOf(answer, ToolAnswers.isRefusal(answer));
    } catch (RuntimeException failed) {
      return resultOf(ToolAnswers.ofFailure(failed), true);
    }
  }

  private static McpSchema.CallToolResult resultOf(String text, boolean error) {
    return McpSchema.CallToolResult.builder(List.of(McpSchema.TextContent.builder(text).build()))
        .isError(error)
        .build();
  }
}
