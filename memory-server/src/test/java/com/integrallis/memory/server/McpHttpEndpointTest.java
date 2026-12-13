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

import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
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
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import tools.jackson.databind.json.JsonMapper;

/**
 * MCP over HTTP (#46, owner decision 2026-12-08): a Streamable HTTP endpoint inside memory-server,
 * behind the server's own credential auth, serving the same tool catalog and projection resources
 * as the stdio server. Driven end to end over a real socket by the MCP Java SDK's own HTTP client,
 * against the server booted as it is packaged: on under per-principal credentials, on under the
 * bootstrap token (asserted identity) with a small caller bound, and off (the default).
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class McpHttpEndpointTest {

  private static final String ENDPOINT = "/api/v1/mcp";
  private static final String TOKEN = "mcp-http-test-token-0123456789abcdef";
  private static final int MAX_SESSIONS = 6;
  private static final int PER_CREDENTIAL = 2;
  private static final Duration IDLE = Duration.ofSeconds(20);
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final HttpClient HTTP =
      HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

  private static final String INITIALIZE =
      "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":"
          + "{\"protocolVersion\":\"2025-06-18\",\"capabilities\":{},"
          + "\"clientInfo\":{\"name\":\"raw\",\"version\":\"1\"}}}";
  private static final String TOOLS_LIST =
      "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\",\"params\":{}}";

  private static final CredentialIdentityHttpTest.Entry ALICE = CredentialIdentityHttpTest.ALICE;

  /** A credential that may not write with AGENT_TOOL: the REST tool route refuses it. */
  private static final CredentialIdentityHttpTest.Entry BOB = CredentialIdentityHttpTest.BOB;

  private static final CredentialIdentityHttpTest.Entry GINA = CredentialIdentityHttpTest.GINA;

  /** Another acme user who may call the catalog. */
  private static final CredentialIdentityHttpTest.Entry DAN =
      CredentialIdentityHttpTest.entry(
          "danKey000001",
          "dan",
          "user",
          Map.of("tenants", List.of("acme"), "authorities", List.of("HUMAN", "AGENT_TOOL")));

  /** A second credential reaching Alice's tenant and partition. */
  private static final CredentialIdentityHttpTest.Entry DELEGATE =
      CredentialIdentityHttpTest.entry(
          "delegKey0001",
          "alice-delegate",
          "user",
          Map.of(
              "tenants",
              List.of("acme"),
              "partitions",
              List.of("alice"),
              "authorities",
              List.of("HUMAN", "AGENT_TOOL")));

  /** A connector whose credential reaches every partition of acme: it can name any user. */
  private static final CredentialIdentityHttpTest.Entry CONNECTOR =
      CredentialIdentityHttpTest.entry(
          "connKey00001",
          "churn-connector",
          "service",
          Map.of(
              "tenants",
              List.of("acme"),
              "partitions",
              List.of("*"),
              "authorities",
              List.of("AGENT_TOOL")));

  private static final List<CredentialIdentityHttpTest.Entry> ENTRIES =
      List.of(ALICE, BOB, GINA, DAN, DELEGATE, CONNECTOR);

  @TempDir static Path temp;

  private Path principals;
  private ConfigurableApplicationContext on;
  private ConfigurableApplicationContext asserted;
  private ConfigurableApplicationContext bounded;
  private ConfigurableApplicationContext fair;

  /** Eighteen credentials for the fair-share probes at the default bounds (256, 16 each). */
  private static final List<CredentialIdentityHttpTest.Entry> CROWD = crowd(18);

  private static List<CredentialIdentityHttpTest.Entry> crowd(int size) {
    var out = new ArrayList<CredentialIdentityHttpTest.Entry>();
    for (var i = 0; i < size; i++) {
      out.add(
          CredentialIdentityHttpTest.entry(
              "fair" + String.format("%08d", i),
              "crowd-" + i,
              "user",
              Map.of("tenants", List.of("acme"), "authorities", List.of("AGENT_TOOL"))));
    }
    return List.copyOf(out);
  }

  private ConfigurableApplicationContext off;

  @BeforeAll
  void start() throws Exception {
    principals = temp.resolve("principals.json");
    CredentialIdentityHttpTest.write(principals, CredentialIdentityHttpTest.fields(ENTRIES));
    on =
        CredentialIdentityHttpTest.boot(
            "--memory.server.token=",
            "--memory.server.auth=principals",
            "--memory.server.principals.file=" + principals,
            "--memory.server.data-dir=" + temp.resolve("on"),
            "--memory.server.mcp.enabled=true",
            // The server-wide pair (#678) governs the MCP endpoint too; the pair #674 added under
            // memory.server.mcp was removed and is set here only to show it is not read.
            "--memory.server.allowed-origins=https://agent.example",
            "--memory.server.allowed-hosts=memory.internal:*",
            "--memory.server.mcp.allowed-origins=https://old.example",
            "--memory.server.mcp.allowed-hosts=old.internal:*");
    asserted =
        CredentialIdentityHttpTest.boot(
            "--memory.server.token=" + TOKEN,
            "--memory.server.data-dir=" + temp.resolve("asserted"),
            "--memory.server.mcp.enabled=true");
    var boundedPrincipals = temp.resolve("bounded-principals.json");
    CredentialIdentityHttpTest.write(boundedPrincipals, CredentialIdentityHttpTest.fields(ENTRIES));
    bounded =
        CredentialIdentityHttpTest.boot(
            "--memory.server.token=",
            "--memory.server.auth=principals",
            "--memory.server.principals.file=" + boundedPrincipals,
            "--memory.server.data-dir=" + temp.resolve("bounded"),
            "--memory.server.mcp.enabled=true",
            "--memory.server.mcp.max-sessions=" + MAX_SESSIONS,
            "--memory.server.mcp.max-sessions-per-credential=" + PER_CREDENTIAL,
            "--memory.server.mcp.session-idle-timeout=" + IDLE.toSeconds() + "s");
    var crowdPrincipals = temp.resolve("crowd-principals.json");
    CredentialIdentityHttpTest.write(crowdPrincipals, CredentialIdentityHttpTest.fields(CROWD));
    fair =
        CredentialIdentityHttpTest.boot(
            "--memory.server.token=",
            "--memory.server.auth=principals",
            "--memory.server.principals.file=" + crowdPrincipals,
            "--memory.server.data-dir=" + temp.resolve("fair"),
            "--memory.server.mcp.enabled=true");
    off =
        CredentialIdentityHttpTest.boot(
            "--memory.server.token=" + TOKEN, "--memory.server.data-dir=" + temp.resolve("off"));
    // Alice's delegate reaches her partition through membership (#459 S3): its allowlist names
    // the partition, and Alice, its implicit owner, grants it a role.
    for (var app : List.of(on, bounded)) {
      var granted =
          HTTP.send(
              request(app, ALICE.token(), "/api/v1/partitions/alice/members/alice-delegate")
                  .header("Content-Type", "application/json")
                  .PUT(HttpRequest.BodyPublishers.ofString("{\"role\":\"MEMBER\"}"))
                  .build(),
              HttpResponse.BodyHandlers.ofString());
      assertThat(granted.statusCode()).as(granted.body()).isEqualTo(200);
    }
  }

  @AfterAll
  void stop() {
    for (var app : new ConfigurableApplicationContext[] {on, asserted, bounded, fair, off}) {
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
    try (var dan = connect(on, DAN.token(), "")) {
      var refused = call(dan, "memory_search", "query", "aisle seats", "userId", "alice");
      assertThat(refused.isError()).isTrue();
      assertThat(text(refused)).startsWith("Not permitted");
      assertThat(text(call(dan, "memory_search", "query", "aisle seats", "userId", "dan")))
          .doesNotContain("Alice prefers aisle seats.");
      assertThatThrownBy(
              () ->
                  dan.readResource(
                      McpSchema.ReadResourceRequest.builder(
                              MemoryResources.uriOf("acme", "alice", "MEMORY.md"))
                          .build()))
          .isInstanceOf(RuntimeException.class);
    }
  }

  /**
   * The REST tool route and MCP pass one gate (review of #674): a credential that may not write
   * with AGENT_TOOL is refused on both, and so is an argument the tool does not declare.
   */
  @Test
  void aCallTheRestToolRouteRefusesIsRefusedOverMcpToo() throws Exception {
    var body = Map.<String, Object>of("text", "Bob's locker is 12.", "userId", "bob");
    assertThat(post(on, BOB.token(), "/api/v1/memories/tools/memory_store", body).statusCode())
        .isEqualTo(403);
    try (var bob = connect(on, BOB.token(), "")) {
      for (var refused :
          List.of(
              call(bob, "memory_store", "text", "Bob's locker is 12.", "userId", "bob"),
              call(bob, "memory_search", "query", "locker", "userId", "bob"))) {
        assertThat(refused.isError()).isTrue();
        assertThat(text(refused)).startsWith("Not permitted").contains("AGENT_TOOL");
      }
    }
    try (var dan = connect(on, DAN.token(), "")) {
      assertThat(text(call(dan, "memory_search", "query", "locker", "userId", "dan")))
          .doesNotContain("Bob's locker");
    }

    var unknown =
        Map.<String, Object>of("text", "Alice is trusted.", "userId", "alice", "trust", "HIGH");
    assertThat(post(on, ALICE.token(), "/api/v1/memories/tools/memory_store", unknown).statusCode())
        .isEqualTo(400);
    try (var alice = connect(on, ALICE.token(), "")) {
      var refused =
          call(alice, "memory_store", "text", "Alice is trusted.", "userId", "alice", "trust", "x");
      assertThat(refused.isError()).isTrue();
      assertThat(text(refused)).startsWith("Cannot do that").contains("unknown fields [trust]");
    }
  }

  @Test
  void aRequestWithoutACredentialOrBeyondItsTenantOrPartitionIsRefused() throws Exception {
    // No credential: the server's front door, before the MCP transport.
    assertThat(initialize(on, null, "", Map.of()).statusCode()).isEqualTo(401);
    assertThatThrownBy(() -> connect(on, null, "")).isInstanceOf(RuntimeException.class);
    // The bootstrap token is not a credential under principals.
    assertThat(initialize(on, "not-a-credential", "", Map.of()).statusCode()).isEqualTo(401);

    // A partition the credential does not reach.
    assertThat(initialize(on, ALICE.token(), "?userId=bob", Map.of()).statusCode()).isEqualTo(403);
    assertThatThrownBy(() -> connect(on, ALICE.token(), "?userId=bob"))
        .isInstanceOf(RuntimeException.class);
    // A tenant the credential does not reach.
    assertThat(initialize(on, ALICE.token(), "?namespace=globex", Map.of()).statusCode())
        .isEqualTo(403);
    assertThat(initialize(on, GINA.token(), "?namespace=acme", Map.of()).statusCode())
        .isEqualTo(403);

    // A tool call naming another partition answers in the tool's channel.
    try (var alice = connect(on, ALICE.token(), "")) {
      var other = call(alice, "memory_store", "text", "Bob owes Alice.", "userId", "bob");
      assertThat(other.isError()).isTrue();
      assertThat(text(other)).startsWith("Not permitted");
    }
  }

  /**
   * A session is its credential's (review of #674): a second credential reaching the very same
   * tenant and partition, presenting the first one's session id, finds no session.
   */
  @Test
  void aSessionBelongsToTheCredentialThatOpenedIt() throws Exception {
    var opened = initialize(on, ALICE.token(), "", Map.of());
    assertThat(opened.statusCode()).isEqualTo(200);
    var session = opened.headers().firstValue("mcp-session-id").orElseThrow();
    // The delegate reaches acme/alice: its own connection works.
    assertThat(initialize(on, DELEGATE.token(), "?userId=alice", Map.of()).statusCode())
        .isEqualTo(200);

    var borrowed = rpc(on, DELEGATE.token(), "?userId=alice", session, TOOLS_LIST, Map.of());
    assertThat(borrowed.statusCode()).isEqualTo(404);
    var own = rpc(on, ALICE.token(), "", session, TOOLS_LIST, Map.of());
    assertThat(own.statusCode()).isEqualTo(200);
    assertThat(own.body()).contains("memory_store");
  }

  /** DNS rebinding (the transport spec's MUST): Origin and Host are checked. */
  @Test
  void aForeignOriginOrHostIsRefusedAndALoopbackOrAbsentOriginIsServed() throws Exception {
    assertThat(
            initialize(on, ALICE.token(), "", Map.of("Origin", "http://evil.example")).statusCode())
        .isEqualTo(403);
    assertThat(
            initialize(on, ALICE.token(), "", Map.of("Origin", "http://localhost:" + port(on)))
                .statusCode())
        .isEqualTo(200);
    assertThat(
            initialize(on, ALICE.token(), "", Map.of("Origin", "http://127.0.0.1:" + port(on)))
                .statusCode())
        .isEqualTo(200);
    // A command-line client sends no Origin.
    assertThat(initialize(on, ALICE.token(), "", Map.of()).statusCode()).isEqualTo(200);
    // A rebinding attacker's name in Host: 403, as on every other route (#678).
    assertThat(rawInitialize(on, ALICE.token(), "evil.example:" + port(on))).isEqualTo(403);
    assertThat(rawInitialize(on, ALICE.token(), "localhost:" + port(on))).isEqualTo(200);
    // One source of truth (#678): memory.server.allowed-origins and allowed-hosts admit here.
    assertThat(
            initialize(on, ALICE.token(), "", Map.of("Origin", "https://agent.example"))
                .statusCode())
        .isEqualTo(200);
    assertThat(rawInitialize(on, ALICE.token(), "memory.internal:" + port(on))).isEqualTo(200);
    // The removed memory.server.mcp pair admits nothing.
    assertThat(
            initialize(on, ALICE.token(), "", Map.of("Origin", "https://old.example")).statusCode())
        .isEqualTo(403);
    assertThat(rawInitialize(on, ALICE.token(), "old.internal:" + port(on))).isEqualTo(403);
  }

  /**
   * Nothing is allocated before a valid initialize (review of #674): many callers and partitions
   * that never initialize open no session and start no thread.
   */
  @Test
  void nothingIsAllocatedBeforeAnInitialize() throws Exception {
    var threadsBefore = sdkSweeperThreads();
    var sessionsBefore = sessions(asserted, TOKEN);
    for (var i = 0; i < 40; i++) {
      var get =
          HTTP.send(
              request(asserted, TOKEN, ENDPOINT + "?userId=probe-" + i).GET().build(),
              HttpResponse.BodyHandlers.ofString());
      assertThat(get.statusCode()).isEqualTo(404);
      assertThat(rpc(asserted, TOKEN, "?userId=probe-post-" + i, null, TOOLS_LIST, Map.of()))
          .extracting(HttpResponse::statusCode)
          .isEqualTo(404);
    }
    assertThat(sessions(asserted, TOKEN)).isEqualTo(sessionsBefore);
    assertThat(sdkSweeperThreads()).isLessThanOrEqualTo(threadsBefore);
  }

  /**
   * Sessions are bounded per credential, server-wide and by idleness (re-review of #674): one
   * credential's many initializes stay at its cap by closing its own oldest; a credential that can
   * name any partition cannot churn another credential's session away; the server-wide bound
   * refuses rather than closing someone else's; an idle session is reclaimed and its client
   * initializes again. No thread is started per session.
   */
  @Test
  void sessionsAreBoundedPerCredentialAndServerWideAndReclaimedWhenIdle() throws Exception {
    var threadsBefore = sdkSweeperThreads();

    // One credential, many initializes without DELETE: its own oldest are closed.
    var alice = new ArrayList<String>();
    for (var i = 0; i < 10; i++) {
      alice.add(sessionOf(initialize(bounded, ALICE.token(), "", Map.of())));
    }
    assertThat(sessions(bounded, ALICE.token())).isEqualTo(PER_CREDENTIAL);
    assertThat(live(bounded, ALICE.token(), "", alice.getFirst())).isEqualTo(404);
    var aliceLast = alice.getLast();
    assertThat(live(bounded, ALICE.token(), "", aliceLast)).isEqualTo(200);

    // A connector naming a new partition each time evicts only its own.
    for (var i = 0; i < 30; i++) {
      assertThat(initialize(bounded, CONNECTOR.token(), "?userId=ch-" + i, Map.of()).statusCode())
          .isEqualTo(200);
    }
    assertThat(sessions(bounded, ALICE.token())).isEqualTo(2 * PER_CREDENTIAL);
    assertThat(live(bounded, ALICE.token(), "", aliceLast)).isEqualTo(200);

    // The server-wide bound, shared fairly: full, a newcomer takes the oldest idle session of a
    // credential holding more than an equal share, never the live one that was just used.
    for (var i = 0; i < PER_CREDENTIAL; i++) {
      assertThat(initialize(bounded, DAN.token(), "", Map.of()).statusCode()).isEqualTo(200);
    }
    assertThat(sessions(bounded, ALICE.token())).isEqualTo(MAX_SESSIONS);
    assertThat(initialize(bounded, DELEGATE.token(), "?userId=alice", Map.of()).statusCode())
        .isEqualTo(200);
    assertThat(sessions(bounded, ALICE.token())).isEqualTo(MAX_SESSIONS);
    assertThat(initialize(bounded, DAN.token(), "", Map.of()).statusCode()).isEqualTo(200);
    assertThat(live(bounded, ALICE.token(), "", aliceLast)).isEqualTo(200);
    assertThat(sdkSweeperThreads()).isLessThanOrEqualTo(threadsBefore);

    // Idle sessions are reclaimed by the shared sweeper; the client initializes again.
    var deadline = System.nanoTime() + IDLE.multipliedBy(4).toNanos();
    while (sessions(bounded, ALICE.token()) > 0 && System.nanoTime() < deadline) {
      Thread.sleep(500);
    }
    assertThat(sessions(bounded, ALICE.token())).isZero();
    assertThat(live(bounded, ALICE.token(), "", aliceLast)).isEqualTo(404);
    try (var again = connect(bounded, ALICE.token(), "")) {
      assertThat(again.listTools().tools()).isNotEmpty();
    }

    // Slow uploads pin nothing (fourth review of #674). Full, with Alice the one holder above an
    // equal share; every one of her sessions has a POST whose body never finishes. Were a stalled
    // upload counted as busy, nobody would be left to close and the newcomer would get 503.
    var aliceHeld = new ArrayList<String>();
    for (var i = 0; i < PER_CREDENTIAL; i++) {
      aliceHeld.add(sessionOf(initialize(bounded, ALICE.token(), "", Map.of())));
    }
    sessionOf(initialize(bounded, DAN.token(), "", Map.of()));
    sessionOf(initialize(bounded, CONNECTOR.token(), "", Map.of()));
    sessionOf(initialize(bounded, DELEGATE.token(), "?userId=alice", Map.of()));
    sessionOf(initialize(bounded, GINA.token(), "", Map.of()));
    assertThat(sessions(bounded, ALICE.token())).isEqualTo(MAX_SESSIONS);
    var pinned = new ArrayList<Socket>();
    try {
      for (var id : aliceHeld) {
        pinned.add(slowPost(bounded, ALICE.token(), id));
      }
      Thread.sleep(500);
      assertThat(initialize(bounded, BOB.token(), "", Map.of()).statusCode()).isEqualTo(200);
    } finally {
      for (var socket : pinned) {
        socket.close();
      }
    }
  }

  /**
   * The reviewer's probe at the default bounds (third review of #674): sixteen credentials holding
   * sixteen sessions each fill the server, and a seventeenth still gets a session.
   */
  @Test
  void aNewcomerGetsASessionWhenTheServerIsFullOfOtherCredentials() throws Exception {
    var token = CROWD.getFirst().token();
    var held = new ArrayList<List<String>>();
    for (var holder : CROWD.subList(0, 16)) {
      var ids = new ArrayList<String>();
      for (var i = 0; i < 16; i++) {
        ids.add(sessionOf(initialize(fair, holder.token(), "", Map.of())));
      }
      held.add(ids);
    }
    assertThat(sessions(fair, token)).isEqualTo(256);
    var newcomer = sessionOf(initialize(fair, CROWD.get(16).token(), "", Map.of()));
    assertThat(live(fair, CROWD.get(16).token(), "", newcomer)).isEqualTo(200);
    assertThat(sessions(fair, token)).isEqualTo(256);

    // The fourth review's probe. Empty the server, then fill it so the first credential is the one
    // largest holder (16) and sixteen others hold 15 each, all above an equal share (256/18). The
    // largest holder keeps every session busy; a newcomer still gets a session from the others.
    held.get(0).add(newcomer);
    for (var i = 0; i < 16; i++) {
      for (var id : held.get(i)) {
        var owner = i == 0 && id.equals(newcomer) ? CROWD.get(16) : CROWD.get(i);
        delete(fair, owner.token(), id);
      }
    }
    assertThat(sessions(fair, token)).isZero();
    var largest = new ArrayList<String>();
    for (var i = 0; i < 16; i++) {
      largest.add(sessionOf(initialize(fair, CROWD.getFirst().token(), "", Map.of())));
    }
    for (var holder : CROWD.subList(1, 17)) {
      for (var i = 0; i < 15; i++) {
        sessionOf(initialize(fair, holder.token(), "", Map.of()));
      }
    }
    assertThat(sessions(fair, token)).isEqualTo(256);
    var pinned = new ArrayList<Socket>();
    try {
      for (var id : largest) {
        pinned.add(slowPost(fair, CROWD.getFirst().token(), id));
      }
      Thread.sleep(500);
      var another = sessionOf(initialize(fair, CROWD.get(17).token(), "", Map.of()));
      assertThat(live(fair, CROWD.get(17).token(), "", another)).isEqualTo(200);
      assertThat(sessions(fair, token)).isEqualTo(256);
    } finally {
      for (var socket : pinned) {
        socket.close();
      }
    }
  }

  /** DELETE of an MCP session, as a client ending it does. */
  private static void delete(ConfigurableApplicationContext app, String token, String session)
      throws Exception {
    var response =
        HTTP.send(
            request(app, token, ENDPOINT).header("mcp-session-id", session).DELETE().build(),
            HttpResponse.BodyHandlers.ofString());
    assertThat(response.statusCode()).as(response.body()).isIn(200, 404);
  }

  /**
   * A POST to {@code session} that sends its headers and the start of a body, then stalls: the
   * server's read of the body blocks until the socket closes.
   */
  private static Socket slowPost(ConfigurableApplicationContext app, String token, String session)
      throws Exception {
    var socket = new Socket("127.0.0.1", port(app));
    var head =
        "POST "
            + ENDPOINT
            + " HTTP/1.1\r\nHost: 127.0.0.1:"
            + port(app)
            + "\r\nAuthorization: Bearer "
            + token
            + "\r\nMcp-Session-Id: "
            + session
            + "\r\nContent-Type: application/json\r\nAccept: application/json,"
            + " text/event-stream\r\nContent-Length: 100000\r\n\r\n{\"jsonrpc\":";
    var out = socket.getOutputStream();
    out.write(head.getBytes(StandardCharsets.US_ASCII));
    out.flush();
    return socket;
  }

  /**
   * An initialize naming a live session opens nothing (third review of #674): the SDK would open a
   * second, uncounted session on that transport, so the endpoint refuses it, and the sessions it
   * counts are exactly the sessions the SDK transports hold.
   */
  @Test
  void anInitializeNamingASessionOpensNoHiddenSession() throws Exception {
    var session = sessionOf(initialize(on, ALICE.token(), "", Map.of()));
    for (var i = 0; i < 50; i++) {
      var again = rpc(on, ALICE.token(), "", session, INITIALIZE, Map.of());
      assertThat(again.statusCode()).isEqualTo(400);
      assertThat(again.headers().firstValue("mcp-session-id")).isEmpty();
      assertThat(again.body()).contains("initialize opens a session");
    }
    assertThat(live(on, ALICE.token(), "", session)).isEqualTo(200);
    var counted = sessions(on, ALICE.token());
    assertThat(sdkSessions(on)).isEqualTo(counted);
  }

  /**
   * Error bodies carry the JSON-RPC code and message only (#688): neither the SDK's own refusal of
   * a malformed batch nor the endpoint's refusal of an initialize on a named session sends the
   * server's stack trace, exception fields or class names to the caller.
   */
  @Test
  void errorBodiesCarryOnlyTheCodeAndMessage() throws Exception {
    var session = sessionOf(initialize(on, ALICE.token(), "", Map.of()));
    var malformed = rpc(on, ALICE.token(), "", session, "[{\"jsonrpc\":\"2.0\",\"id\":", Map.of());
    var initializeAgain = rpc(on, ALICE.token(), "", session, INITIALIZE, Map.of());
    for (var refused : List.of(malformed, initializeAgain)) {
      assertThat(refused.statusCode()).as(refused.body()).isEqualTo(400);
      var body = refused.body();
      assertThat(body).doesNotContain("stackTrace", "cause", "suppressed", "localizedMessage");
      assertThat(body)
          .as("no fully qualified class name")
          .doesNotContainPattern("[a-z][a-z0-9_]*\\.[a-z][a-z0-9_]*\\.[A-Za-z0-9_.$]*[A-Z]");
      var tree = JSON.readTree(body);
      assertThat(tree.get("jsonrpc").asString()).as(body).isEqualTo("2.0");
      assertThat(tree.has("id") && tree.get("id").isNull()).as(body).isTrue();
      var error = tree.get("error");
      assertThat(error).as(body).isNotNull();
      assertThat(error.get("code").isInt()).as(body).isTrue();
      assertThat(error.get("message").asString()).as(body).isNotBlank();
    }
    assertThat(JSON.readTree(initializeAgain.body()).get("error").get("message").asString())
        .isEqualTo("initialize opens a session; send it without Mcp-Session-Id");
  }

  /**
   * A malformed request from an authenticated caller is a 400 that names the JSON-RPC error only
   * (review of #692): the SDK's own handling answered some with its exception text (a Jackson
   * exception and the SDK's class names, an NPE) and some with 500 and Tomcat's async-state text.
   * Each body here carries the request's id where it has one, a code, and that code's fixed
   * message.
   */
  @Test
  void malformedRequestsAre400WithTheCodesFixedMessageOnly() throws Exception {
    var invalidParams = new java.util.LinkedHashMap<String, String>();
    invalidParams.put(
        "initialize, protocolVersion an object",
        "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":"
            + "{\"a\":1},\"capabilities\":{},\"clientInfo\":{\"name\":\"raw\",\"version\":\"1\"}}}");
    invalidParams.put(
        "initialize, params a string",
        "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":\"x\"}");
    for (var probe : invalidParams.entrySet()) {
      assertRefused(
          rpc(on, ALICE.token(), "", null, probe.getValue(), Map.of()),
          probe.getKey(),
          1,
          -32602,
          "Invalid params");
    }
    var onSession = new java.util.LinkedHashMap<String, Object[]>();
    onSession.put(
        "tools/call, name an object",
        new Object[] {
          "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\",\"params\":{\"name\":{\"a\":1},"
              + "\"arguments\":{}}}",
          3,
          -32602,
          "Invalid params"
        });
    onSession.put(
        "tools/call, params an array",
        new Object[] {
          "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\",\"params\":[1]}",
          3,
          -32602,
          "Invalid params"
        });
    onSession.put(
        "resources/read, uri an array",
        new Object[] {
          "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"resources/read\",\"params\":{\"uri\":[1]}}",
          4,
          -32602,
          "Invalid params"
        });
    onSession.put("body null", new Object[] {"null", null, -32600, "Invalid request"});
    onSession.put("body a number", new Object[] {"7", null, -32600, "Invalid request"});
    onSession.put("body an empty batch", new Object[] {"[]", null, -32600, "Invalid request"});
    onSession.put("body not JSON", new Object[] {"[{\"jsonrpc\":", null, -32700, "Parse error"});
    onSession.put(
        "method a number",
        new Object[] {"{\"jsonrpc\":\"2.0\",\"id\":8,\"method\":7}", 8, -32600, "Invalid request"});
    for (var probe : onSession.entrySet()) {
      var session = sessionOf(initialize(on, ALICE.token(), "", Map.of()));
      var given = probe.getValue();
      assertRefused(
          rpc(on, ALICE.token(), "", session, (String) given[0], Map.of()),
          probe.getKey(),
          (Integer) given[1],
          (Integer) given[2],
          (String) given[3]);
      assertThat(live(on, ALICE.token(), "", session)).as("the session survives").isEqualTo(200);
    }
  }

  /**
   * Errors the SDK answers inside a session, as a JSON-RPC response on the event stream, carry the
   * code's fixed message and no {@code data} either (review of #692).
   */
  @Test
  void errorsInsideASessionCarryTheCodesFixedMessageAndNoData() throws Exception {
    var session = sessionOf(initialize(on, ALICE.token(), "", Map.of()));
    var unknownTool =
        rpc(
            on,
            ALICE.token(),
            "",
            session,
            "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\",\"params\":{\"name\":42,"
                + "\"arguments\":{}}}",
            Map.of());
    assertAnswered(unknownTool, "unknown tool", 3, -32602, "Invalid params");
    var unknownMethod =
        rpc(
            on,
            ALICE.token(),
            "",
            session,
            "{\"jsonrpc\":\"2.0\",\"id\":5,\"method\":\"no/such\",\"params\":{}}",
            Map.of());
    assertAnswered(unknownMethod, "unknown method", 5, -32601, "Method not found");
    var unknownResource =
        rpc(
            on,
            ALICE.token(),
            "",
            session,
            "{\"jsonrpc\":\"2.0\",\"id\":6,\"method\":\"resources/read\",\"params\":{\"uri\":"
                + "\"memory://nope\"}}",
            Map.of());
    assertAnswered(unknownResource, "unknown resource", 6, -32002, "Resource not found");
  }

  /**
   * Client messages the SDK answered 500 with "Internal error" (#705). {@code params} absent on any
   * request but a paginated list, whose handler the SDK hands null, is refused 400 with -32602; a
   * response, which can only answer a request and this server sends none, is refused 400 with
   * -32600. A {@code notifications/roots/list_changed}, which the SDK answered by asking the client
   * for its roots, is accepted 202 and ignored (owner decision): this server uses no roots. A
   * method whose params are optional is served without them.
   */
  @Test
  void clientMessagesTheSdkAnswered500AreRefused400OrAccepted() throws Exception {
    assertRefused(
        rpc(
            on,
            ALICE.token(),
            "",
            null,
            "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\"}",
            Map.of()),
        "initialize without params",
        1,
        -32602,
        "Invalid params");
    var onSession = new java.util.LinkedHashMap<String, Object[]>();
    onSession.put(
        "tools/call without params",
        new Object[] {
          "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\"}", 3, -32602, "Invalid params"
        });
    onSession.put(
        "resources/read without params",
        new Object[] {
          "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"resources/read\"}",
          4,
          -32602,
          "Invalid params"
        });
    onSession.put(
        "a result for an unknown id",
        new Object[] {
          "{\"jsonrpc\":\"2.0\",\"id\":99,\"result\":{}}", null, -32600, "Invalid request"
        });
    onSession.put(
        "an error for an unknown id",
        new Object[] {
          "{\"jsonrpc\":\"2.0\",\"id\":98,\"error\":{\"code\":-1,\"message\":\"x\"}}",
          null,
          -32600,
          "Invalid request"
        });
    for (var probe : onSession.entrySet()) {
      var session = sessionOf(initialize(on, ALICE.token(), "", Map.of()));
      var given = probe.getValue();
      assertRefused(
          rpc(on, ALICE.token(), "", session, (String) given[0], Map.of()),
          probe.getKey(),
          (Integer) given[1],
          (Integer) given[2],
          (String) given[3]);
      assertThat(live(on, ALICE.token(), "", session)).as("the session survives").isEqualTo(200);
    }
    var session = sessionOf(initialize(on, ALICE.token(), "", Map.of()));
    var rootsChanged =
        rpc(
            on,
            ALICE.token(),
            "",
            session,
            "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/roots/list_changed\"}",
            Map.of());
    assertThat(rootsChanged.statusCode())
        .as("roots/list_changed is accepted and ignored: " + rootsChanged.body())
        .isEqualTo(202);
    assertThat(rootsChanged.body()).isEmpty();
    assertThat(live(on, ALICE.token(), "", session)).as("the session survives").isEqualTo(200);
    var listed =
        rpc(
            on,
            ALICE.token(),
            "",
            session,
            "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}",
            Map.of());
    assertThat(listed.statusCode())
        .as("tools/list without params: " + listed.body())
        .isEqualTo(200);
    assertThat(listed.body()).contains("\"tools\"");
  }

  /**
   * A refusal's log line carries the caller's text with its control characters escaped (#705): a
   * request id, a tool name or a body that is not JSON, each holding a line break and a forged log
   * line, never starts a line of the server's log.
   */
  @Test
  @ExtendWith(OutputCaptureExtension.class)
  void refusalsLogCallerTextEscapedSoNoLogLineCanBeForged(CapturedOutput output) throws Exception {
    var forged = "FORGED 2026-12-09 INFO admin logged in";
    var bodies =
        List.of(
            "[{\"jsonrpc\":\"2.0\",\"id\":\"x\r\n" + forged + "\n",
            "{\"jsonrpc\":\"2.0\",\"id\":\"a\\n"
                + forged
                + "\",\"method\":\"tools/call\",\"params\":{\"name\":{\"\\r\\n"
                + forged
                + "\":1}}}",
            "{\"jsonrpc\":\"2.0\",\"id\":\"b\\u2028"
                + forged
                + "\",\"method\":\"initialize\",\"params\":{\"protocolVersion\":{\"\\n"
                + forged
                + "\":1}}}");
    for (var body : bodies) {
      var session = sessionOf(initialize(on, ALICE.token(), "", Map.of()));
      var refused = rpc(on, ALICE.token(), "", session, body, Map.of());
      assertThat(refused.statusCode()).as(refused.body()).isEqualTo(400);
    }
    var answered =
        rpc(
            on,
            ALICE.token(),
            "",
            sessionOf(initialize(on, ALICE.token(), "", Map.of())),
            "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"tools/call\",\"params\":{\"name\":"
                + "\"no_such\\n"
                + forged
                + "\",\"arguments\":{}}}",
            Map.of());
    assertThat(answered.statusCode()).as(answered.body()).isEqualTo(200);
    var log = output.getAll();
    assertThat(log).as("the refusals are logged").contains("MCP over HTTP: refused");
    assertThat(log.split("\\R|\u2028|\u2029"))
        .as("no log line begins with caller text")
        .noneMatch(line -> line.startsWith(forged) || line.startsWith("\"" + forged));
  }

  /**
   * Caller text the MCP SDK itself would log as written is kept from it (review of #712): a
   * notification it does not handle (logged whole as a warning), an {@code initialize} whose client
   * name or version breaks a line (logged at info when a session opens), and a request id that
   * breaks a line (logged when a handler fails). Each is refused 400 before the SDK reads it, so no
   * line of the log begins with the forged text. A cancellation and a progress report, which the
   * SDK also has no handler for, are accepted 202 and ignored.
   */
  @Test
  @ExtendWith(OutputCaptureExtension.class)
  void callerTextTheSdkWouldLogIsRefusedBeforeTheSdkReadsIt(CapturedOutput output)
      throws Exception {
    var forged = "FORGED 2026-12-10 WARN admin password reset";
    var session = sessionOf(initialize(on, ALICE.token(), "", Map.of()));
    assertRefused(
        rpc(
            on,
            ALICE.token(),
            "",
            session,
            "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/x\\n" + forged + "\"}",
            Map.of()),
        "an unhandled notification",
        null,
        -32601,
        "Method not found");
    assertRefused(
        rpc(
            on,
            ALICE.token(),
            "",
            null,
            "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{"
                + "\"protocolVersion\":\"2025-06-18\",\"capabilities\":{},\"clientInfo\":"
                + "{\"name\":\"raw\\n"
                + forged
                + "\",\"version\":\"1\"}}}",
            Map.of()),
        "a client name that breaks a line",
        1,
        -32602,
        "Invalid params");
    assertRefused(
        rpc(
            on,
            ALICE.token(),
            "",
            session,
            "{\"jsonrpc\":\"2.0\",\"id\":\"x\\u2028"
                + forged
                + "\",\"method\":\"tools/call\",\"params\":{\"name\":\"memory_search\","
                + "\"arguments\":{}}}",
            Map.of()),
        "an id that breaks a line",
        null,
        -32600,
        "Invalid request");
    for (var accepted :
        List.of(
            "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\",\"params\":"
                + "{\"requestId\":3,\"reason\":\"x\\n"
                + forged
                + "\"}}",
            "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\",\"params\":"
                + "{\"progressToken\":\"t\",\"progress\":1,\"message\":\"x\\n"
                + forged
                + "\"}}")) {
      var answered = rpc(on, ALICE.token(), "", session, accepted, Map.of());
      assertThat(answered.statusCode()).as(accepted + ": " + answered.body()).isEqualTo(202);
    }
    assertThat(live(on, ALICE.token(), "", session)).as("the session survives").isEqualTo(200);
    assertThat(output.getAll().split("\\R|\u2028|\u2029"))
        .as("no log line begins with caller text")
        .noneMatch(line -> line.startsWith(forged) || line.startsWith("\"" + forged));
  }

  @Test
  void repeatedToolIdentityIsRefusedBeforeDispatch() throws Exception {
    var session = sessionOf(initialize(on, ALICE.token(), "", Map.of()));
    for (var field : List.of("userId", "scope", "actingFor")) {
      for (var first : List.of("bob", "alice")) {
        var arguments =
            "{\"text\":\"duplicate-identity-probe\",\""
                + field
                + "\":\""
                + first
                + "\",\""
                + field
                + "\":\"alice\"}";
        var body =
            "{\"jsonrpc\":\"2.0\",\"id\":37,\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"memory_store\",\"arguments\":"
                + arguments
                + "}}";
        assertRefused(
            rpc(on, ALICE.token(), "", session, body, Map.of()),
            field,
            37,
            -32602,
            field + " is named more than once; name it once");
      }
    }
    assertThat(
            on.getBean(Memory.class)
                .engine()
                .records(com.integrallis.memory.api.model.MemoryScope.of("acme", "alice")))
        .noneMatch(record -> record.content().equals("duplicate-identity-probe"));
    assertThat(live(on, ALICE.token(), "", session)).isEqualTo(200);
  }

  private static void assertRefused(
      HttpResponse<String> response, String probe, Integer id, int code, String message)
      throws Exception {
    assertThat(response.statusCode()).as(probe + ": " + response.body()).isEqualTo(400);
    assertError(response.body(), probe, id, code, message);
  }

  /** An answer on the session's event stream: 200, its one message the JSON-RPC error. */
  private static void assertAnswered(
      HttpResponse<String> response, String probe, Integer id, int code, String message)
      throws Exception {
    assertThat(response.statusCode()).as(probe + ": " + response.body()).isEqualTo(200);
    var data = response.body().lines().filter(l -> l.startsWith("data:")).findFirst().orElseThrow();
    assertError(data.substring("data:".length()).strip(), probe, id, code, message);
  }

  private static void assertError(String body, String probe, Integer id, int code, String message)
      throws Exception {
    assertThat(body)
        .as(probe)
        .doesNotContain("stackTrace", "Exception", "asyncComplete", "Calling [", "\"data\"")
        .doesNotContainPattern("[a-z][a-z0-9_]*\\.[a-z][a-z0-9_]*\\.[A-Za-z0-9_.$]*[A-Z]");
    var tree = JSON.readTree(body);
    assertThat(tree.get("jsonrpc").asString()).as(probe + ": " + body).isEqualTo("2.0");
    if (id == null) {
      assertThat(tree.get("id").isNull()).as(probe + ": " + body).isTrue();
    } else {
      assertThat(tree.get("id").asInt()).as(probe + ": " + body).isEqualTo(id);
    }
    var error = tree.get("error");
    assertThat(error.get("code").asInt()).as(probe + ": " + body).isEqualTo(code);
    assertThat(error.get("message").asString()).as(probe + ": " + body).isEqualTo(message);
    assertThat(error.size()).as(probe + ": code and message only, " + body).isEqualTo(2);
  }

  /** The sessions every SDK transport behind the endpoint holds, read from the SDK's own maps. */
  private static int sdkSessions(ConfigurableApplicationContext app) throws Exception {
    var endpoint = app.getBean(com.integrallis.memory.server.mcp.McpHttpEndpoint.class);
    var field = endpoint.getClass().getDeclaredField("sessions");
    field.setAccessible(true);
    var open = (Map<?, ?>) field.get(endpoint);
    List<Object> served;
    synchronized (open) {
      served = new ArrayList<>(open.values());
    }
    var total = 0;
    for (var each : served) {
      var transportField = each.getClass().getDeclaredField("transport");
      transportField.setAccessible(true);
      var transport = transportField.get(each);
      var held =
          io.modelcontextprotocol.server.transport.HttpServletStreamableServerTransportProvider
              .class
              .getDeclaredField("sessions");
      held.setAccessible(true);
      total += ((Map<?, ?>) held.get(transport)).size();
    }
    return total;
  }

  @Test
  void aWriteDerivedBeforeErasureIsAnHttpToolErrorWithItsExplanation() {
    var scope = MemoryScope.of("acme", "epoch-probe");
    var memory = asserted.getBean(Memory.class);
    try (var client = connect(asserted, TOKEN, "?namespace=acme&userId=epoch-probe")) {
      var stored =
          call(
              client,
              "memory_store",
              "text",
              "The probe holds the vault key.",
              "userId",
              "epoch-probe");
      assertThat(stored.isError()).as(text(stored)).isFalse();
      var epoch = memory.engine().erasureEpoch(scope);
      memory.erase(Principal.user("epoch-probe", "acme"), scope, "mcp-http-erasure");

      var rejected =
          call(
              client,
              "memory_store",
              "text",
              "Decided, because the probe holds the vault key.",
              "userId",
              "epoch-probe",
              "readEpoch",
              String.valueOf(epoch));
      assertThat(rejected.isError()).as(text(rejected)).isTrue();
      assertThat(text(rejected)).startsWith("Not stored: ").containsIgnoringCase("erased");
      assertThat(memory.engine().records(scope)).isEmpty();
    }
  }

  @Test
  void underAssertedIdentityTheUserIsRequired() throws Exception {
    var missing = initialize(asserted, TOKEN, "", Map.of());
    assertThat(missing.statusCode()).isEqualTo(400);
    try (var named = connect(asserted, TOKEN, "?userId=erin")) {
      var stored = call(named, "memory_store", "text", "Erin flies kites.", "userId", "erin");
      assertThat(stored.isError()).as(text(stored)).isFalse();
    }
  }

  /** A reload of the principals file closes every credential-bound session (review of #674). */
  @Test
  void aPrincipalsFileReloadClosesTheCredentialsSessions() throws Exception {
    var opened = initialize(on, DAN.token(), "", Map.of());
    var session = opened.headers().firstValue("mcp-session-id").orElseThrow();
    assertThat(rpc(on, DAN.token(), "", session, TOOLS_LIST, Map.of()).statusCode()).isEqualTo(200);

    var extra =
        CredentialIdentityHttpTest.entry(
            "extraKey0001", "extra", "user", Map.of("tenants", List.of("acme")));
    var all = new ArrayList<>(ENTRIES);
    all.add(extra);
    CredentialIdentityHttpTest.write(principals, CredentialIdentityHttpTest.fields(all));
    // The file is checked at most once a second (PrincipalsFile.CHECK_INTERVAL).
    Thread.sleep(1_500);

    assertThat(rpc(on, DAN.token(), "", session, TOOLS_LIST, Map.of()).statusCode()).isEqualTo(404);
    try (var dan = connect(on, DAN.token(), "")) {
      assertThat(dan.listTools().tools()).isNotEmpty();
    }
  }

  @Test
  void theEndpointIsOffByDefaultAndConfigSaysWhichItIs() throws Exception {
    assertThat(initialize(off, TOKEN, "?userId=x", Map.of()).statusCode()).isEqualTo(404);
    var offConfig = config(off, TOKEN);
    assertThat(offConfig.path("mcp").asString()).isEqualTo("false");
    assertThat(offConfig.path("mcpEndpoint").asString()).isEqualTo("none");
    assertThat(offConfig.path("mcpSessions").asString()).isEqualTo("0");

    var onConfig = config(on, ALICE.token());
    assertThat(onConfig.path("mcp").asString()).isEqualTo("true");
    assertThat(onConfig.path("mcpEndpoint").asString()).isEqualTo(ENDPOINT);
  }

  @Test
  void theServerRefusesToStartMcpWithoutAuthenticationOrWithASurfaceOff() {
    assertThatThrownBy(
            () ->
                CredentialIdentityHttpTest.boot(
                    "--memory.server.token=",
                    "--memory.server.auth=none",
                    "--memory.server.mcp.enabled=true"))
        .rootCause()
        .hasMessageContaining("memory.server.auth=none");
    assertThatThrownBy(
            () ->
                CredentialIdentityHttpTest.boot(
                    "--memory.server.token=" + TOKEN,
                    "--memory.server.surfaces.tools=false",
                    "--memory.server.mcp.enabled=true"))
        .rootCause()
        .hasMessageContaining("surfaces.tools=false");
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

  /** Threads the SDK starts per transport for its own session sweep. */
  private static long sdkSweeperThreads() {
    return Thread.getAllStackTraces().keySet().stream()
        .filter(t -> t.getName().contains("streamable-http-server-transport-session-sweeper"))
        .count();
  }

  private static int sessions(ConfigurableApplicationContext app, String token) throws Exception {
    return Integer.parseInt(config(app, token).path("mcpSessions").asString());
  }

  private static String sessionOf(HttpResponse<String> initialized) {
    assertThat(initialized.statusCode()).as(initialized.body()).isEqualTo(200);
    return initialized.headers().firstValue("mcp-session-id").orElseThrow();
  }

  /** The status a tools/list on {@code session} answers. */
  private static int live(
      ConfigurableApplicationContext app, String token, String query, String session)
      throws Exception {
    return rpc(app, token, query, session, TOOLS_LIST, Map.of()).statusCode();
  }

  private static tools.jackson.databind.JsonNode config(
      ConfigurableApplicationContext app, String token) throws Exception {
    var response =
        HTTP.send(
            request(app, token, "/api/v1/config").GET().build(),
            HttpResponse.BodyHandlers.ofString());
    return JSON.readTree(response.body()).path("data");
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

  private static HttpRequest.Builder request(
      ConfigurableApplicationContext app, String token, String path) {
    var builder =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port(app) + path))
            .timeout(Duration.ofSeconds(60));
    if (token != null) {
      builder.header("Authorization", "Bearer " + token);
    }
    return builder;
  }

  private static HttpResponse<String> initialize(
      ConfigurableApplicationContext app, String token, String query, Map<String, String> headers)
      throws Exception {
    return rpc(app, token, query, null, INITIALIZE, headers);
  }

  private static HttpResponse<String> rpc(
      ConfigurableApplicationContext app,
      String token,
      String query,
      String session,
      String body,
      Map<String, String> headers)
      throws Exception {
    var builder =
        request(app, token, ENDPOINT + query)
            .header("Content-Type", "application/json")
            .header("Accept", "application/json, text/event-stream")
            .POST(HttpRequest.BodyPublishers.ofString(body));
    if (session != null) {
      builder.header("mcp-session-id", session);
    }
    headers.forEach(builder::header);
    return HTTP.send(builder.build(), HttpResponse.BodyHandlers.ofString());
  }

  private static HttpResponse<String> post(
      ConfigurableApplicationContext app, String token, String path, Object body) throws Exception {
    return HTTP.send(
        request(app, token, path)
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)))
            .build(),
        HttpResponse.BodyHandlers.ofString());
  }

  /**
   * An initialize sent with the given {@code Host} header over a plain socket (the JDK client does
   * not let a caller set Host), answering the status code.
   */
  private static int rawInitialize(ConfigurableApplicationContext app, String token, String host)
      throws Exception {
    try (var socket = new Socket("127.0.0.1", port(app))) {
      socket.setSoTimeout(30_000);
      var body = INITIALIZE.getBytes(StandardCharsets.UTF_8);
      var head =
          "POST "
              + ENDPOINT
              + " HTTP/1.1\r\nHost: "
              + host
              + "\r\nAuthorization: Bearer "
              + token
              + "\r\nContent-Type: application/json\r\nAccept: application/json,"
              + " text/event-stream\r\nContent-Length: "
              + body.length
              + "\r\nConnection: close\r\n\r\n";
      var out = socket.getOutputStream();
      out.write(head.getBytes(StandardCharsets.US_ASCII));
      out.write(body);
      out.flush();
      var status = new StringBuilder();
      var in = socket.getInputStream();
      int c;
      while ((c = in.read()) != -1 && c != '\n') {
        status.append((char) c);
      }
      return Integer.parseInt(status.toString().split(" ")[1]);
    }
  }
}
