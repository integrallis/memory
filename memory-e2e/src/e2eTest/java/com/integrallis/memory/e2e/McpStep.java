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
package com.integrallis.memory.e2e;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.transport.ServerParameters;
import io.modelcontextprotocol.client.transport.StdioClientTransport;
import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.spec.McpSchema;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The {@code mcp} step: memory-mcp-server's stdio server (the {@code memory-mcp-server} launcher
 * {@code :memory-mcp-server:installDist} installs) started as its own process against the
 * scenario's data directory, and one tool called through the MCP Java SDK's stock client, as an
 * agent's MCP host reaches it (McpMemoryServerMain, McpMemoryServerTest.connect).
 *
 * <pre>
 * - mcp:
 *     user: dana                     # --user
 *     tenant: default                # --tenant; default "default", the REST namespace default
 *     tool: memory_store
 *     arguments: {text: "...", userId: dana}
 *     embedder: COORDINATE           # optional --embedder; the launcher's default otherwise
 *     readOnly: false                # optional --read-only
 *     via: cli                       # optional: the command line's `memory mcp` instead (#46)
 * </pre>
 *
 * <p>With {@code via: cli} the process is the installed {@code memory} command line ({@code
 * :memory-cli:installDist}), started as {@code memory --store <data dir> --tenant T --user U mcp
 * [--read-only]}: the MCP server an MCP host launches from the command line, on the store the CLI
 * opens embedded. It embeds with the command line's default model, the MCP launcher's default too,
 * so {@code embedder} is refused there.
 *
 * <p>The data directory has one writer at a time (memory-store-embedded's {@code writer.lock}), so
 * the step stops the server, runs the MCP process on its data directory, and starts the server
 * again on the same directory and environment, as the {@code restart} step does; {@code
 * server.config} is asserted after that start. The embedder must be the server's: run the server
 * with {@code MEMORY_EMBEDDER=minilm}, the MCP launcher's default, or name the server's model.
 *
 * <p>The response's status is 0 when the tool answered and 1 when it answered with {@code isError}
 * (a refusal in the tool's channel); its body is {@code {"isError", "text", "tools"}}: the text of
 * the tool's first content item and the names the server listed.
 */
final class McpStep {

  private final Path launcher;
  private final boolean cli;

  McpStep(Path launcher) {
    this(launcher, false);
  }

  /**
   * A step through {@code launcher}: memory-mcp-server's, or with {@code cli} the {@code memory}
   * command line's {@code mcp} command.
   */
  McpStep(Path launcher, boolean cli) {
    this.launcher = launcher;
    this.cli = cli;
  }

  /** The command line for {@code args} against {@code dataDir}. */
  List<String> command(JsonNode args, Path dataDir) {
    var command = new ArrayList<String>();
    if (cli) {
      command.add("--store");
      command.add(dataDir.toString());
    }
    command.add("--tenant");
    command.add(args.path("tenant").asText("default"));
    command.add("--user");
    var user = args.path("user").asText("");
    if (user.isBlank()) {
      throw new IllegalArgumentException("an mcp step needs user; read " + args);
    }
    command.add(user);
    var embedder = args.path("embedder").asText("");
    if (cli) {
      if (!embedder.isBlank()) {
        throw new IllegalArgumentException("an mcp step via cli takes no embedder; read " + args);
      }
      command.add("mcp");
    } else {
      command.add("--data-dir");
      command.add(dataDir.toString());
    }
    if (!embedder.isBlank()) {
      command.add("--embedder");
      command.add(embedder);
    }
    if (args.path("readOnly").asBoolean(false)) {
      command.add("--read-only");
    }
    return command;
  }

  /** Runs the MCP process against {@code dataDir}, which no other process may hold, and calls. */
  ServerClient.Response run(JsonNode args, Path dataDir) {
    var tool = args.path("tool").asText("");
    if (tool.isBlank()) {
      throw new IllegalArgumentException("an mcp step needs tool; read " + args);
    }
    var parameters =
        ServerParameters.builder(launcher.toString()).args(command(args, dataDir)).build();
    var transport = new StdioClientTransport(parameters, McpJsonDefaults.getMapper());
    try (var client = McpClient.sync(transport).requestTimeout(Duration.ofMinutes(10)).build()) {
      client.initialize();
      var tools = client.listTools().tools().stream().map(McpSchema.Tool::name).toList();
      Map<String, Object> arguments = new LinkedHashMap<>();
      args.path("arguments")
          .properties()
          .forEach(
              e ->
                  arguments.put(
                      e.getKey(), ServerClient.JSON.convertValue(e.getValue(), Object.class)));
      var result =
          client.callTool(McpSchema.CallToolRequest.builder(tool).arguments(arguments).build());
      var text =
          result.content().isEmpty()
                  || !(result.content().getFirst() instanceof McpSchema.TextContent content)
              ? ""
              : content.text();
      return response(Boolean.TRUE.equals(result.isError()), text, tools);
    }
  }

  /** The response a scenario's expectations read. */
  static ServerClient.Response response(boolean isError, String text, List<String> tools) {
    var body = (ObjectNode) ServerClient.JSON.createObjectNode();
    body.put("isError", isError);
    body.put("text", text);
    var names = body.putArray("tools");
    tools.forEach(names::add);
    return new ServerClient.Response(
        isError ? 1 : 0,
        body.toString(),
        body,
        java.net.http.HttpHeaders.of(Map.of(), (k, v) -> true));
  }
}
