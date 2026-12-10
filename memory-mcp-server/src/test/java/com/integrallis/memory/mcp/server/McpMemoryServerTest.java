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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.mcp.MemoryResources;
import com.integrallis.memory.mcp.MemoryTools;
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
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * #46: the tool catalog and the projection resources served by the official MCP Java SDK over
 * stdio, driven end to end by the SDK's stock {@link McpSyncClient} in a child JVM.
 */
class McpMemoryServerTest {

  private static final List<String> CATALOG =
      List.of(
          "memory_store",
          "memory_search",
          "memory_get",
          "memory_delete",
          "working_memory_add",
          "working_memory_get",
          "working_memory_clear",
          "task_begin",
          "task_note",
          "task_end",
          "task_status",
          "memory_types_list");

  @Test
  void aStockClientListsToolsAndResourcesAndCompletesAStoreRecallRoundTrip() {
    try (var client = connect()) {
      var tools = client.listTools().tools();
      assertThat(tools)
          .extracting(McpSchema.Tool::name)
          .containsSubsequence(CATALOG)
          .contains("cantor_guarded_ingest", "cantor_guarded_retrieve")
          .doesNotContain("cantor_guarded_snapshot");
      var store =
          tools.stream().filter(t -> t.name().equals("memory_store")).findFirst().orElseThrow();
      assertThat(store.description()).contains("long-term memory");
      assertThat(store.inputSchema())
          .containsEntry("type", "object")
          .containsEntry("required", List.of("text", "userId"));

      var before = client.listResources().resources();
      assertThat(before).extracting(McpSchema.Resource::name).contains("index.md", "MEMORY.md");
      assertThat(before).allMatch(r -> r.uri().startsWith("memory://acme/jordan/"));

      var stored = call(client, "memory_store", "text", "Jordan drinks tea.", "userId", "jordan");
      assertThat(stored.isError()).isFalse();
      assertThat(text(stored)).startsWith("Stored memory mem-");

      var found = call(client, "memory_search", "query", "Jordan drinks tea.", "userId", "jordan");
      assertThat(found.isError()).isFalse();
      assertThat(text(found)).contains("Jordan drinks tea.");

      // The write changed the projection, and the listing follows it without a restart.
      var after = client.listResources().resources();
      assertThat(after).hasSizeGreaterThan(before.size());
      var index =
          client.readResource(
              McpSchema.ReadResourceRequest.builder(
                      MemoryResources.uriOf("acme", "jordan", "MEMORY.md"))
                  .build());
      assertThat(((McpSchema.TextResourceContents) index.contents().getFirst()).text())
          .contains("Jordan drinks tea.")
          .contains("Jordan prefers window seats.");
    }
  }

  /**
   * A tool call cannot state trust (#448, #651): every writing tool refuses an argument it does not
   * declare, by name, and writes nothing, so the level a write records is the server's.
   */
  @Test
  void aWritingToolRefusesStatedTrustByNameAndWritesNothing() {
    try (var client = connect()) {
      for (var key : List.of("trust", "trustRaisedBy", "verified", "authority")) {
        var text = "Stated " + key + ": the vault code is 1234.";
        var stored =
            call(
                client,
                "memory_store",
                Map.<String, Object>of("text", text, "userId", "jordan", key, "AUTHORITATIVE"));
        assertThat(text(stored)).as(key).contains("does not take").contains(key);
        var staged =
            call(
                client,
                "working_memory_add",
                Map.<String, Object>of(
                    "sessionId", "s-trust", "userId", "jordan", "content", text, key, "x"));
        assertThat(text(staged)).as(key).contains("does not take").contains(key);
        assertThat(text(call(client, "memory_search", "query", text, "userId", "jordan")))
            .doesNotContain(text);
      }
    }
  }

  @Test
  void deniedCallsAnswerInTheToolsChannelNeverAsATransportError() {
    try (var client = connect()) {
      var otherUser = call(client, "memory_search", "query", "seats", "userId", "mallory");
      assertThat(otherUser.isError()).isTrue();
      assertThat(text(otherUser)).startsWith("Not permitted").contains("jordan");

      // Working memory included (#157): another user's session can be neither extended nor
      // cleared through a server acting for jordan.
      var otherSession =
          call(
              client,
              "working_memory_add",
              Map.<String, Object>of(
                  "sessionId", "s-m", "userId", "mallory", "content", "injected"));
      assertThat(otherSession.isError()).isTrue();
      assertThat(text(otherSession)).startsWith("Not permitted");
      var otherClear =
          call(
              client,
              "working_memory_clear",
              Map.<String, Object>of("sessionId", "s-m", "userId", "mallory"));
      assertThat(otherClear.isError()).isTrue();
      assertThat(text(otherClear)).startsWith("Not permitted");
      // And mallory's session (seeded as s-m) is not jordan's s-m: naming its id as jordan reads
      // and clears jordan's own, which is empty, and never shows or removes mallory's turn.
      var sameId = Map.<String, Object>of("sessionId", "s-m", "userId", "jordan");
      assertThat(text(call(client, "working_memory_get", sameId)))
          .doesNotContain(FixtureServerMain.MALLORY_SESSION_TURN);
      assertThat(text(call(client, "working_memory_clear", sameId)))
          .isEqualTo("Working memory was already empty.");

      var missing = call(client, "memory_store", "userId", "jordan");
      assertThat(missing.isError()).isTrue();

      // A guarded tool throws on a forged resource; the binding answers in the tool's channel.
      var forged = new LinkedHashMap<String, Object>(guardedQuery());
      forged.put("resource", FixtureServerMain.WEB.asData());
      var refused = call(client, "cantor_guarded_retrieve", Map.of("query", forged));
      assertThat(refused.isError()).isTrue();
      assertThat(text(refused))
          .as("the caller's input refused keeps its explanation (#702)")
          .startsWith("Cannot do that: unknown fields [resource]; a query takes ")
          .isNotEqualTo(com.integrallis.memory.mcp.ToolAnswers.FAILED);

      // The session is still usable afterwards: nothing above ended it.
      assertThat(call(client, "memory_types_list", Map.of()).isError()).isFalse();
    }
  }

  /**
   * The server acts for one user, and its resources are that user's projection. A resource uri
   * names a user too, so reading another user's uri must not render that user's memory: the tools
   * already refuse a call naming another userId, and resources/read must agree. The read handler
   * takes the user from the uri, so this holds only because the SDK dispatches a read to a
   * registered resource's handler alone, and only this user's files are registered; the test pins
   * that (class-1 defect hunt, 2026-11-04: not reproduced).
   */
  @Test
  void aResourceUriNamingAnotherUserIsNotServed() {
    try (var client = connect()) {
      var uri = MemoryResources.uriOf("acme", "mallory", "MEMORY.md");
      String served;
      try {
        var result = client.readResource(McpSchema.ReadResourceRequest.builder(uri).build());
        served = ((McpSchema.TextResourceContents) result.contents().getFirst()).text();
      } catch (RuntimeException refused) {
        served = "";
      }
      assertThat(served).doesNotContain(FixtureServerMain.MALLORY_SECRET);
    }
  }

  @Test
  void aReadOnlyScopeRefusesWritesWithAMessage() {
    try (var client = connect("--read-only")) {
      assertThat(client.listResources().resources())
          .allSatisfy(r -> assertThat(r.description()).contains("read-only"));

      var refused =
          call(
              client,
              "memory_store",
              "text",
              "Jordan now prefers aisle seats.",
              "userId",
              "jordan");
      assertThat(refused.isError()).isTrue();
      assertThat(text(refused)).startsWith("Not permitted");

      // Working memory too (#157): neither an appended turn nor a clear gets past the attachment,
      // and the session still reads back as it was.
      var session =
          Map.<String, Object>of("sessionId", FixtureServerMain.SESSION, "userId", "jordan");
      var appended = new LinkedHashMap<String, Object>(session);
      appended.put("content", "Jordan cancelled the Lisbon trip.");
      var add = call(client, "working_memory_add", appended);
      assertThat(add.isError()).isTrue();
      assertThat(text(add)).startsWith("Not permitted");
      var clear = call(client, "working_memory_clear", session);
      assertThat(clear.isError()).isTrue();
      assertThat(text(clear)).startsWith("Not permitted");
      var read = call(client, "working_memory_get", session);
      assertThat(read.isError()).isFalse();
      assertThat(text(read)).contains(FixtureServerMain.SESSION_TURN).doesNotContain("cancelled");

      var index =
          client.readResource(
              McpSchema.ReadResourceRequest.builder(
                      MemoryResources.uriOf("acme", "jordan", "MEMORY.md"))
                  .build());
      assertThat(((McpSchema.TextResourceContents) index.contents().getFirst()).text())
          .doesNotContain("aisle")
          .contains("Jordan prefers window seats.");
    }
  }

  @Test
  void theServerExitsWhenTheClientClosesItsInput() throws Exception {
    var java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
    var process =
        new ProcessBuilder(
                java,
                "--add-modules=jdk.incubator.vector",
                "-cp",
                System.getProperty("java.class.path"),
                FixtureServerMain.class.getName(),
                "--tenant",
                "acme",
                "--user",
                "jordan")
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .start();
    try {
      process.getOutputStream().close();
      assertThat(process.waitFor(60, TimeUnit.SECONDS)).isTrue();
      assertThat(process.exitValue()).isZero();
    } finally {
      process.destroyForcibly();
    }
  }

  @Test
  void toolSchemasAreDerivedFromTheCatalogParameters() {
    var spec = new MemoryTools(FixtureServerMain.seeded(), "acme").tool("memory_search").get();
    var tool = McpMemoryServer.toolOf(spec);

    assertThat(tool.name()).isEqualTo("memory_search");
    assertThat(tool.description()).isEqualTo(spec.description());
    assertThat(tool.inputSchema())
        .containsEntry("type", "object")
        .containsEntry("required", List.of("query", "userId"));
    @SuppressWarnings("unchecked")
    var properties = (Map<String, Object>) tool.inputSchema().get("properties");
    assertThat(properties)
        .containsOnlyKeys("query", "userId", "memoryType", "limit", "agentId", "explain");
    assertThat(properties.get("explain"))
        .asInstanceOf(org.assertj.core.api.InstanceOfAssertFactories.MAP)
        .containsEntry("type", "boolean");
    assertThat(properties.get("limit"))
        .isEqualTo(
            Map.of("type", "integer", "description", "How many memories to return (default 5)"));
  }

  @Test
  void optionsNameTheTenantAndTheUserTheServerActsFor() {
    var options =
        McpMemoryServerMain.Options.parse(
            new String[] {"--tenant", "t1", "--user", "u1", "--data-dir", "/tmp/m", "--read-only"});
    assertThat(options.tenant()).isEqualTo("t1");
    assertThat(options.user()).isEqualTo("u1");
    assertThat(options.dataDir()).contains(Path.of("/tmp/m"));
    assertThat(options.readOnly()).isTrue();
    assertThat(options.embedder()).isEqualTo(McpMemoryServerMain.DEFAULT_EMBEDDER);

    var defaults = McpMemoryServerMain.Options.parse(new String[] {"--tenant", "t", "--user", "u"});
    assertThat(defaults.readOnly()).isFalse();
    assertThat(defaults.dataDir()).isEmpty();
  }

  @Test
  void optionsRefuseAnIncompleteOrUnknownCommandLine() {
    assertThatThrownBy(() -> McpMemoryServerMain.Options.parse(new String[] {"--tenant", "t"}))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("--user");
    assertThatThrownBy(
            () ->
                McpMemoryServerMain.Options.parse(
                    new String[] {"--tenant", "t", "--user", "u", "--http"}))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("--http");
    assertThatThrownBy(() -> McpMemoryServerMain.Options.parse(new String[] {"--tenant"}))
        .isInstanceOf(IllegalArgumentException.class);
  }

  // ------------------------------------------------------------------

  private static McpSyncClient connect(String... extra) {
    var java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
    var args = new ArrayList<String>();
    args.add("--add-modules=jdk.incubator.vector");
    args.add("-cp");
    args.add(System.getProperty("java.class.path"));
    args.add(FixtureServerMain.class.getName());
    args.addAll(List.of("--tenant", "acme", "--user", "jordan"));
    args.addAll(List.of(extra));
    var parameters = ServerParameters.builder(java).args(args).build();
    var transport = new StdioClientTransport(parameters, McpJsonDefaults.getMapper());
    var client = McpClient.sync(transport).requestTimeout(Duration.ofSeconds(60)).build();
    client.initialize();
    return client;
  }

  private static McpSchema.CallToolResult call(McpSyncClient client, String name, String... kv) {
    var arguments = new LinkedHashMap<String, Object>();
    for (var i = 0; i < kv.length; i += 2) {
      arguments.put(kv[i], kv[i + 1]);
    }
    return call(client, name, arguments);
  }

  private static McpSchema.CallToolResult call(
      McpSyncClient client, String name, Map<String, Object> arguments) {
    return client.callTool(McpSchema.CallToolRequest.builder(name).arguments(arguments).build());
  }

  private static String text(McpSchema.CallToolResult result) {
    return ((McpSchema.TextContent) result.content().getFirst()).text();
  }

  private static Map<String, Object> guardedQuery() {
    return Map.of(
        "question",
        "Owner?",
        "validAt",
        1,
        "knownAt",
        1,
        "k",
        1,
        "candidateLimit",
        2,
        "mode",
        "alias");
  }
}
