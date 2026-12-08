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
package com.integrallis.memory.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.mcp.MemoryResources;
import com.integrallis.memory.mcp.server.McpMemoryServerMain;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.spec.McpSchema;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import tools.jackson.databind.json.JsonMapper;

/**
 * MCP over HTTP (#46, owner decision 2026-12-08): a Streamable HTTP endpoint inside memory-server,
 * behind the server's own credential auth, serving the same tool catalog and projection resources
 * as the stdio server. Driven end to end over a real socket by the MCP Java SDK's own HTTP client,
 * against the server booted as it is packaged, once with {@code memory.server.mcp.enabled=true}
 * under per-principal credentials and once with the default (off).
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class McpHttpEndpointTest {

  private static final String ENDPOINT = "/api/v1/mcp";
  private static final String TOKEN = "mcp-http-test-token-0123456789abcdef";
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final HttpClient HTTP =
      HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

  private static final CredentialIdentityHttpTest.Entry ALICE = CredentialIdentityHttpTest.ALICE;
  private static final CredentialIdentityHttpTest.Entry BOB = CredentialIdentityHttpTest.BOB;
  private static final CredentialIdentityHttpTest.Entry GINA = CredentialIdentityHttpTest.GINA;

  @TempDir static Path temp;

  private ConfigurableApplicationContext on;
  private ConfigurableApplicationContext off;

  @BeforeAll
  void start() throws Exception {
    var file = temp.resolve("principals.json");
    CredentialIdentityHttpTest.write(
        file, CredentialIdentityHttpTest.fields(List.of(ALICE, BOB, GINA)));
    on =
        CredentialIdentityHttpTest.boot(
            "--memory.server.token=",
            "--memory.server.auth=principals",
            "--memory.server.principals.file=" + file,
            "--memory.server.data-dir=" + temp.resolve("on"),
            "--memory.server.mcp.enabled=true");
    off =
        CredentialIdentityHttpTest.boot(
            "--memory.server.token=" + TOKEN, "--memory.server.data-dir=" + temp.resolve("off"));
  }

  @AfterAll
  void stop() {
    for (var app : new ConfigurableApplicationContext[] {on, off}) {
      if (app != null) {
        app.close();
      }
    }
  }

  @Test
  void theSdkClientListsTheStdioCatalogAndTheCallersProjectionOverHttp() throws Exception {
    try (var alice = connect(on, ALICE.token(), "")) {
      var names = alice.listTools().tools().stream().map(McpSchema.Tool::name).toList();
      // The stdio server's catalog, as memory-mcp-server registers it, in the same order.
      assertThat(names).isNotEmpty().containsExactlyElementsOf(stdioToolNames());

      call(alice, "memory_store", "text", "Alice keeps bees.", "userId", "alice");
      var resources = alice.listResources().resources();
      assertThat(resources).extracting(McpSchema.Resource::name).contains("index.md", "MEMORY.md");
      assertThat(resources).allMatch(r -> r.uri().startsWith("memory://acme/alice/"));
    }
  }

  @Test
  void anAuthenticatedPrincipalStoresAndSearchesThroughTheCatalog() throws Exception {
    try (var alice = connect(on, ALICE.token(), "")) {
      var stored =
          call(alice, "memory_store", "text", "Alice prefers aisle seats.", "userId", "alice");
      assertThat(stored.isError()).as(text(stored)).isFalse();
      assertThat(text(stored)).startsWith("Stored memory mem-");

      var found = call(alice, "memory_search", "query", "aisle seats", "userId", "alice");
      assertThat(found.isError()).as(text(found)).isFalse();
      assertThat(text(found)).contains("Alice prefers aisle seats.");

      var index =
          alice.readResource(
              McpSchema.ReadResourceRequest.builder(
                      MemoryResources.uriOf("acme", "alice", "MEMORY.md"))
                  .build());
      assertThat(((McpSchema.TextResourceContents) index.contents().getFirst()).text())
          .contains("Alice prefers aisle seats.");
    }
    // Another principal of the same tenant reaches none of it.
    try (var bob = connect(on, BOB.token(), "")) {
      var refused = call(bob, "memory_search", "query", "aisle seats", "userId", "alice");
      assertThat(refused.isError()).isTrue();
      assertThat(text(refused)).startsWith("Not permitted");
      assertThat(text(call(bob, "memory_search", "query", "aisle seats", "userId", "bob")))
          .doesNotContain("Alice prefers aisle seats.");
      assertThatThrownBy(
              () ->
                  bob.readResource(
                      McpSchema.ReadResourceRequest.builder(
                              MemoryResources.uriOf("acme", "alice", "MEMORY.md"))
                          .build()))
          .isInstanceOf(RuntimeException.class);
    }
  }

  @Test
  void aRequestWithoutACredentialOrBeyondItsTenantOrPartitionIsRefused() throws Exception {
    // No credential: the server's front door, before the MCP transport.
    assertThat(initialize(on, null, "").statusCode()).isEqualTo(401);
    assertThatThrownBy(() -> connect(on, null, "")).isInstanceOf(RuntimeException.class);
    // The bootstrap token is not a credential under principals.
    assertThat(initialize(on, "not-a-credential", "").statusCode()).isEqualTo(401);

    // A partition the credential does not reach.
    assertThat(initialize(on, ALICE.token(), "?userId=bob").statusCode()).isEqualTo(403);
    assertThatThrownBy(() -> connect(on, ALICE.token(), "?userId=bob"))
        .isInstanceOf(RuntimeException.class);
    // A tenant the credential does not reach.
    assertThat(initialize(on, ALICE.token(), "?namespace=globex").statusCode()).isEqualTo(403);
    assertThat(initialize(on, GINA.token(), "?namespace=acme").statusCode()).isEqualTo(403);

    // A tool call naming another partition answers in the tool's channel.
    try (var alice = connect(on, ALICE.token(), "")) {
      var other = call(alice, "memory_store", "text", "Bob owes Alice.", "userId", "bob");
      assertThat(other.isError()).isTrue();
      assertThat(text(other)).startsWith("Not permitted");
    }

    // A session is its credential's: another credential presenting its id finds no session.
    var opened = initialize(on, ALICE.token(), "");
    assertThat(opened.statusCode()).isEqualTo(200);
    var session = opened.headers().firstValue("mcp-session-id").orElseThrow();
    var hijack =
        post(
            on,
            BOB.token(),
            "",
            session,
            "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\",\"params\":{}}");
    assertThat(hijack.statusCode()).isEqualTo(404);
    var own =
        post(
            on,
            ALICE.token(),
            "",
            session,
            "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\",\"params\":{}}");
    assertThat(own.statusCode()).isEqualTo(200);
    assertThat(own.body()).contains("memory_store");
  }

  @Test
  void theEndpointIsOffByDefaultAndConfigSaysWhichItIs() throws Exception {
    assertThat(initialize(off, TOKEN, "").statusCode()).isEqualTo(404);
    var offConfig = JSON.readTree(get(off, TOKEN, "/api/v1/config").body()).path("data");
    assertThat(offConfig.path("mcp").asString()).isEqualTo("false");
    assertThat(offConfig.path("mcpEndpoint").asString()).isEqualTo("none");

    var onConfig = JSON.readTree(get(on, ALICE.token(), "/api/v1/config").body()).path("data");
    assertThat(onConfig.path("mcp").asString()).isEqualTo("true");
    assertThat(onConfig.path("mcpEndpoint").asString()).isEqualTo(ENDPOINT);
  }

  // ------------------------------------------------------------------

  /** The tool names the stdio server registers, read from a running stdio server. */
  private List<String> stdioToolNames() throws Exception {
    var memory = on.getBean(Memory.class);
    try (var feed = new PipedOutputStream();
        var input = new PipedInputStream(feed)) {
      var server =
          McpMemoryServerMain.start(
              new McpMemoryServerMain.Options("acme", "alice", Optional.empty(), "unused", false),
              memory,
              List.of(),
              input,
              OutputStream.nullOutputStream());
      try {
        return server.toolNames();
      } finally {
        server.close();
      }
    }
  }

  private static int port(ConfigurableApplicationContext app) {
    return ((WebServerApplicationContext) app).getWebServer().getPort();
  }

  private static McpSyncClient connect(
      ConfigurableApplicationContext app, String token, String query) {
    var request = HttpRequest.newBuilder();
    if (token != null) {
      request.header("Authorization", "Bearer " + token);
    }
    var transport =
        HttpClientStreamableHttpTransport.builder("http://127.0.0.1:" + port(app))
            .endpoint(ENDPOINT + query)
            .requestBuilder(request)
            .build();
    var client = McpClient.sync(transport).requestTimeout(Duration.ofSeconds(60)).build();
    try {
      client.initialize();
    } catch (RuntimeException failed) {
      client.close();
      throw failed;
    }
    return client;
  }

  private static McpSchema.CallToolResult call(McpSyncClient client, String name, String... kv) {
    var arguments = new LinkedHashMap<String, Object>();
    for (var i = 0; i < kv.length; i += 2) {
      arguments.put(kv[i], kv[i + 1]);
    }
    return client.callTool(McpSchema.CallToolRequest.builder(name).arguments(arguments).build());
  }

  private static String text(McpSchema.CallToolResult result) {
    return ((McpSchema.TextContent) result.content().getFirst()).text();
  }

  private static HttpResponse<String> initialize(
      ConfigurableApplicationContext app, String token, String query) throws Exception {
    return post(
        app,
        token,
        query,
        null,
        "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":"
            + "{\"protocolVersion\":\"2025-06-18\",\"capabilities\":{},"
            + "\"clientInfo\":{\"name\":\"raw\",\"version\":\"1\"}}}");
  }

  private static HttpResponse<String> post(
      ConfigurableApplicationContext app, String token, String query, String session, String body)
      throws Exception {
    var builder =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port(app) + ENDPOINT + query))
            .timeout(Duration.ofSeconds(60))
            .header("Content-Type", "application/json")
            .header("Accept", "application/json, text/event-stream")
            .POST(HttpRequest.BodyPublishers.ofString(body));
    if (token != null) {
      builder.header("Authorization", "Bearer " + token);
    }
    if (session != null) {
      builder.header("mcp-session-id", session);
    }
    return HTTP.send(builder.build(), HttpResponse.BodyHandlers.ofString());
  }

  private static HttpResponse<String> get(
      ConfigurableApplicationContext app, String token, String path) throws Exception {
    var request =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port(app) + path))
            .timeout(Duration.ofSeconds(60))
            .header("Authorization", "Bearer " + token)
            .GET()
            .build();
    return HTTP.send(request, HttpResponse.BodyHandlers.ofString());
  }
}
