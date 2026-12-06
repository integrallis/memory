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
package com.integrallis.memory.cli;

import static org.assertj.core.api.Assertions.assertThat;

import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@code memory mcp} (#46): the command line's MCP server, launched as an MCP host launches it (a
 * child process speaking JSON-RPC on stdio) and driven by the MCP Java SDK's stock client. The
 * child embeds with the tests' stub ({@link StubEmbedderMain}), so no weights load.
 */
class McpCommandTest {

  @TempDir Path home;

  private McpSyncClient connect(String... extra) {
    var java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
    var args = new ArrayList<String>();
    args.addAll(List.of(System.getProperty("memory.cli.jvmArgs", "").split(" ")));
    args.addAll(List.of("-cp", System.getProperty("java.class.path")));
    args.add(StubEmbedderMain.class.getName());
    args.addAll(List.of("--store", home.resolve("store").toString(), "--tenant", "acme"));
    args.addAll(List.of("--user", "jordan", "mcp"));
    args.addAll(List.of(extra));
    var parameters =
        ServerParameters.builder(java)
            .args(args)
            .env(Map.of("MEMORY_HOME", home.toString()))
            .build();
    var client =
        McpClient.sync(new StdioClientTransport(parameters, McpJsonDefaults.getMapper()))
            .requestTimeout(Duration.ofSeconds(60))
            .build();
    client.initialize();
    return client;
  }

  private static McpSchema.CallToolResult call(McpSyncClient client, String tool, String... kv) {
    var arguments = new LinkedHashMap<String, Object>();
    for (var i = 0; i < kv.length; i += 2) {
      arguments.put(kv[i], kv[i + 1]);
    }
    return client.callTool(McpSchema.CallToolRequest.builder(tool).arguments(arguments).build());
  }

  private static String text(McpSchema.CallToolResult result) {
    return ((McpSchema.TextContent) result.content().getFirst()).text();
  }

  @Test
  void aStockClientListsTheToolsAndResourcesAndCompletesAStoreSearchRoundTrip() {
    try (var client = connect()) {
      assertThat(client.listTools().tools())
          .extracting(McpSchema.Tool::name)
          .contains("memory_store", "memory_search", "memory_get", "task_begin");
      assertThat(client.listResources().resources())
          .extracting(McpSchema.Resource::name)
          .contains("MEMORY.md");

      var stored = call(client, "memory_store", "text", "Jordan drinks tea.", "userId", "jordan");
      var found =
          call(client, "memory_search", "query", "What does Jordan drink?", "userId", "jordan");

      assertThat(stored.isError()).isFalse();
      assertThat(text(found)).contains("Jordan drinks tea.");
    }
    // The store the server wrote is the store every other command reads, once the child has exited
    // and released the writer lock (closing the client does not wait for that).
    var listed = list();
    for (var waited = 0; listed.exit() == ExitCode.BUSY.code() && waited < 300; waited++) {
      sleep();
      listed = list();
    }
    assertThat(listed.exit()).as(listed.err()).isZero();
    assertThat(listed.out()).contains("Jordan drinks tea.");
  }

  private CliRun list() {
    return CliRun.in(home, "--store", home.resolve("store").toString(), "--tenant", "acme", "list");
  }

  private static void sleep() {
    try {
      Thread.sleep(100);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }

  @Test
  void readOnlyRefusesWritesInTheToolsChannel() {
    try (var client = connect("--read-only")) {
      var refused = call(client, "memory_store", "text", "Nope.", "userId", "jordan");

      assertThat(refused.isError()).isTrue();
    }
  }

  /**
   * Review of #46: read-only means write-free. A call naming an agent is a principal the user's
   * read-only attachment does not cover, so every write tool is refused at the binding layer
   * whatever agentId it names.
   */
  @Test
  void readOnlyRefusesEveryWriteToolWhateverAgentItNames() {
    try (var client = connect("--read-only")) {
      var calls =
          List.of(
              List.of("memory_store", "text", "Nope.", "userId", "jordan", "agentId", "bot"),
              List.of("memory_delete", "memoryId", "m-1", "userId", "jordan", "agentId", "bot"),
              List.of(
                  "working_memory_add",
                  "sessionId",
                  "s1",
                  "userId",
                  "jordan",
                  "content",
                  "x",
                  "agentId",
                  "bot"),
              List.of(
                  "working_memory_clear", "sessionId", "s1", "userId", "jordan", "agentId", "bot"),
              List.of("task_begin", "goal", "g", "userId", "jordan", "agentId", "bot"),
              List.of(
                  "task_note", "taskId", "t-1", "text", "n", "userId", "jordan", "agentId", "bot"),
              List.of(
                  "task_end",
                  "taskId",
                  "t-1",
                  "outcome",
                  "SUCCESS",
                  "userId",
                  "jordan",
                  "agentId",
                  "bot"));
      for (var each : calls) {
        var result =
            call(client, each.getFirst(), each.subList(1, each.size()).toArray(String[]::new));
        assertThat(result.isError()).as(each.getFirst()).isTrue();
        assertThat(text(result))
            .as(each.getFirst())
            .startsWith("Not permitted")
            .contains("read-only");
      }
    }
  }

  /** Review of #46: in read-only mode searches record no read, so the store's log does not grow. */
  @Test
  void readOnlySearchesWriteNothing() throws Exception {
    try (var client = connect()) {
      call(client, "memory_store", "text", "Jordan drinks tea.", "userId", "jordan");
    }
    var log = home.resolve("store").resolve("memories.log");
    awaitFree();
    var before = java.nio.file.Files.readAllBytes(log);
    try (var client = connect("--read-only")) {
      for (var i = 0; i < 3; i++) {
        var found =
            call(client, "memory_search", "query", "What does Jordan drink?", "userId", "jordan");
        assertThat(text(found)).contains("Jordan drinks tea.");
      }
      call(client, "memory_source_search", "query", "tea", "userId", "jordan");
    }
    awaitFree();
    var after = java.nio.file.Files.readAllBytes(log);
    assertThat(after.length)
        .as("memories.log bytes after read-only searches")
        .isEqualTo(before.length);
    assertThat(java.util.Arrays.equals(after, before)).as("memories.log unchanged").isTrue();
  }

  private void awaitFree() {
    for (var waited = 0; list().exit() == ExitCode.BUSY.code() && waited < 300; waited++) {
      sleep();
    }
  }

  @Test
  void againstAServerItIsAUsageError() {
    var run = CliRun.in(home, "--server", "http://127.0.0.1:9", "mcp");

    assertThat(run.exit()).isEqualTo(ExitCode.USAGE.code());
    assertThat(run.err()).contains("--store");
  }
}
