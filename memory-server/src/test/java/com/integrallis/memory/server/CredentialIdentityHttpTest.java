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

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Credential-bound identity, slice S1 of #458 (docs/proposals/credential-identity.md, sections 3.1,
 * 4.2 and 4.3), over a real socket against the server booted as it is packaged.
 *
 * <p>With {@code memory.server.auth=principals} the caller is whoever the presented credential
 * names in the principals file. Request fields may narrow what the credential grants and never
 * widen it: a credential for Alice cannot act as Bob by naming {@code userId: bob}, cannot borrow
 * an agent it was not given by naming {@code agentId}, cannot reach another tenant by naming its
 * {@code namespace}, and cannot write under a trust source or write authority its entry does not
 * list. Revocation takes effect without a restart. The bootstrap token is not a credential in this
 * mode.
 *
 * <p>Only HTTP is used, so this test reads the same on a server without the slice: there the mode
 * is refused at start.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class CredentialIdentityHttpTest {

  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final HttpClient HTTP =
      HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

  /** One principals-file entry and the token that presents it. */
  record Entry(String token, Map<String, Object> fields) {}

  static Entry entry(String keyId, String id, String type, Map<String, Object> more) {
    var secret = "s1-" + id + "-secret-0123456789abcdefghijklmnopqrstuvwxyz";
    var fields = new LinkedHashMap<String, Object>();
    fields.put("keyId", keyId);
    fields.put("secretSha256", sha256(secret));
    fields.put("id", id);
    fields.put("type", type);
    fields.putAll(more);
    return new Entry("mem_" + keyId + "_" + secret, fields);
  }

  static String sha256(String value) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  static final Entry ALICE =
      entry(
          "aliceKey0001",
          "alice",
          "user",
          Map.of(
              "tenants",
              List.of("acme"),
              "agents",
              List.of("alice-assistant"),
              "authorities",
              List.of("HUMAN", "AGENT_TOOL")));
  static final Entry BOB =
      entry(
          "bobKey000001",
          "bob",
          "user",
          Map.of("tenants", List.of("acme"), "authorities", List.of("HUMAN")));
  static final Entry ASSISTANT =
      entry(
          "assistKey001",
          "alice-assistant",
          "agent",
          Map.of(
              "tenants",
              List.of("acme"),
              "partitions",
              List.of("alice"),
              "authorities",
              List.of("AGENT")));
  static final Entry GINA =
      entry(
          "ginaKey00001",
          "gina",
          "user",
          Map.of("tenants", List.of("globex"), "authorities", List.of("HUMAN")));
  static final Entry SLACK =
      entry(
          "slackKey0001",
          "slack-connector",
          "service",
          Map.of(
              "tenants",
              List.of("acme"),
              "partitions",
              List.of("ch-*"),
              "sources",
              List.of("slack"),
              "authorities",
              List.of("HUMAN")));
  static final Entry MULTI =
      entry(
          "multiKey0001",
          "mo",
          "user",
          Map.of(
              "tenants", List.of("acme", "globex"), "authorities", List.of("HUMAN", "AGENT_TOOL")));
  static final Entry CAROL =
      entry(
          "carolKey0001",
          "carol",
          "user",
          Map.of("tenants", List.of("acme"), "authorities", List.of("HUMAN")));
  static final Entry EXPIRED =
      entry(
          "daveKey00001",
          "dave",
          "user",
          Map.of(
              "tenants",
              List.of("acme"),
              "authorities",
              List.of("HUMAN"),
              "notAfter",
              "2020-01-01T00:00:00Z"));

  /** A user whose credential may edit projection files and write with no other authority. */
  static final Entry FRAN =
      entry(
          "franKey00001",
          "fran",
          "user",
          Map.of("tenants", List.of("acme"), "authorities", List.of("FILE_EDIT")));

  static final List<Entry> ALL =
      List.of(ALICE, BOB, ASSISTANT, GINA, SLACK, MULTI, CAROL, EXPIRED, FRAN);

  @TempDir static Path temp;

  private Path file;
  private ConfigurableApplicationContext app;

  static ConfigurableApplicationContext boot(String... args) {
    var all = new ArrayList<>(List.of("--server.port=0", "--memory.server.index=brute"));
    all.addAll(List.of(args));
    return new SpringApplicationBuilder(
            MemoryServerApplication.class,
            StructuredServerIntegrationTest.DeterministicInference.class)
        .profiles("test")
        .run(all.toArray(String[]::new));
  }

  /** Writes the principals file atomically, owner-only, as an operator's tooling would. */
  static void write(Path file, List<Map<String, Object>> entries) throws Exception {
    var partial = file.resolveSibling(file.getFileName() + ".partial");
    Files.deleteIfExists(partial);
    Files.createFile(
        partial,
        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
    Files.writeString(partial, JSON.writeValueAsString(Map.of("principals", entries)));
    Files.move(
        partial,
        file,
        java.nio.file.StandardCopyOption.REPLACE_EXISTING,
        java.nio.file.StandardCopyOption.ATOMIC_MOVE);
  }

  static List<Map<String, Object>> fields(List<Entry> entries) {
    return entries.stream().map(Entry::fields).toList();
  }

  @BeforeAll
  void start() throws Exception {
    file = temp.resolve("principals.json");
    write(file, fields(ALL));
    app =
        boot(
            "--memory.server.token=",
            "--memory.server.auth=principals",
            "--memory.server.principals.file=" + file,
            "--memory.server.data-dir=" + temp.resolve("data"),
            // On, so the projection's write path (#15) reaches its identity check rather than
            // answering 409 for every caller.
            "--memory.server.projection.write-back=true",
            "--memory.server.context.budget-tokens=500",
            "--memory.server.context.tiers.enabled=true",
            "--memory.server.context.tiers.pointers=true",
            "--memory.server.context.tiers.expand=true");
  }

  @AfterAll
  void stop() {
    if (app != null) {
      app.close();
    }
  }

  HttpResponse<String> send(String method, String path, Object body, String token)
      throws Exception {
    var port = ((WebServerApplicationContext) app).getWebServer().getPort();
    var builder =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .timeout(Duration.ofSeconds(60));
    if (token != null) {
      builder.header("Authorization", "Bearer " + token);
    }
    if (body == null) {
      builder.method(method, HttpRequest.BodyPublishers.noBody());
    } else {
      builder
          .header("Content-Type", "application/json")
          .method(method, HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
    }
    return HTTP.send(builder.build(), HttpResponse.BodyHandlers.ofString());
  }

  static JsonNode data(HttpResponse<String> response) {
    return JSON.readTree(response.body()).path("data");
  }

  /**
   * The response body without its {@code timestamp}: the {@code success}, {@code data}, {@code
   * message} and {@code error} fields a leak would have to travel in. A check that a seeded value
   * is absent reads this and not the whole body, because the timestamp's fractional seconds can
   * contain any run of digits (#700: {@code 2026-12-09T21:54:13.441737Z} carried "4417").
   */
  static String withoutTimestamp(HttpResponse<String> response) {
    return withoutTimestamp(response.body());
  }

  static String withoutTimestamp(String body) {
    var node = JSON.readTree(body);
    if (node instanceof ObjectNode object) {
      object.remove("timestamp");
    }
    return JSON.writeValueAsString(node);
  }

  static Map<String, Object> remember(String userId, String text, Object... more) {
    var body = new LinkedHashMap<String, Object>();
    body.put("userId", userId);
    body.put("memoryType", "semantic");
    body.put("text", text);
    body.put("authority", "HUMAN");
    for (var i = 0; i < more.length; i += 2) {
      body.put((String) more[i], more[i + 1]);
    }
    return body;
  }

  @Test
  void theLeakCheckIgnoresTheTimestampAndReadsEveryOtherField() {
    var refusal = "{\"success\":false,\"error\":\"%s\",\"timestamp\":\"%s\"}";
    assertThat(
            withoutTimestamp(refusal.formatted("outside partition", "2026-12-09T21:54:13.441737Z")))
        .as("#700: a refusal whose timestamp carries the digits is not a leak")
        .doesNotContain("4417");
    assertThat(withoutTimestamp(refusal.formatted("Bob's code is 4417", "2026-12-09T21:54:13Z")))
        .as("the same digits in the error field are")
        .contains("4417");
    assertThat(
            withoutTimestamp(
                "{\"success\":true,\"data\":{\"content\":\"code 4417\"},\"timestamp\":\"t\"}"))
        .as("and in the data field")
        .contains("4417");
  }

  @Test
  void aCredentialForAliceCannotActAsBobByNamingHisUserId() throws Exception {
    var bobs =
        send(
            "POST", "/api/v1/memories", remember("bob", "Bob's locker code is 4417."), BOB.token());
    assertThat(bobs.statusCode()).as(bobs.body()).isEqualTo(201);
    assertThat(data(bobs).path("namespace").asString())
        .as("no namespace named: the credential's one tenant")
        .isEqualTo("acme");

    var own =
        send("POST", "/api/v1/memories", remember("alice", "Alice prefers tea."), ALICE.token());
    assertThat(own.statusCode()).as(own.body()).isEqualTo(201);

    var write =
        send("POST", "/api/v1/memories", remember("bob", "Bob quit the team."), ALICE.token());
    assertThat(write.statusCode()).as("writing as Bob with Alice's credential").isEqualTo(403);

    var search =
        send(
            "POST",
            "/api/v1/memories/search",
            Map.of("userId", "bob", "query", "locker code", "limit", 5),
            ALICE.token());
    assertThat(search.statusCode())
        .as("reading Bob's segment with Alice's credential")
        .isEqualTo(403);
    assertThat(withoutTimestamp(search)).doesNotContain("4417");

    var records = send("GET", "/api/v1/records?userId=bob", null, ALICE.token());
    assertThat(records.statusCode()).isEqualTo(403);
    assertThat(withoutTimestamp(records)).doesNotContain("4417");

    var bobReads =
        send(
            "POST",
            "/api/v1/memories/search",
            Map.of("userId", "bob", "query", "locker code", "limit", 5),
            BOB.token());
    assertThat(bobReads.statusCode()).isEqualTo(200);
    assertThat(bobReads.body()).contains("4417");
  }

  @Test
  void anAgentIdTheCredentialWasNotGivenIsRefused() throws Exception {
    var borrowed =
        send(
            "POST",
            "/api/v1/memories",
            remember("alice", "Borrowed agent.", "agentId", "bob-assistant"),
            ALICE.token());
    assertThat(borrowed.statusCode()).as("an agent outside Alice's allowlist").isEqualTo(403);

    var delegated =
        send(
            "POST",
            "/api/v1/memories",
            remember("alice", "Delegated agent.", "agentId", "alice-assistant"),
            ALICE.token());
    assertThat(delegated.statusCode()).as(delegated.body()).isEqualTo(201);

    var asOther =
        send(
            "POST",
            "/api/v1/memories",
            remember(
                "alice",
                "Agent naming another agent.",
                "agentId",
                "bob-assistant",
                "authority",
                "AGENT"),
            ASSISTANT.token());
    assertThat(asOther.statusCode()).as("an agent credential naming another agent").isEqualTo(403);

    // An agent credential reaches Alice's partition through membership (#459 S3, owner decision
    // D2): its allowlist naming the partition is a ceiling, and Alice, its implicit owner, grants
    // it.
    var before =
        send(
            "POST",
            "/api/v1/memories",
            remember("alice", "Before the grant.", "authority", "AGENT"),
            ASSISTANT.token());
    assertThat(before.statusCode()).as(before.body()).isEqualTo(403);
    var granted =
        send(
            "PUT",
            "/api/v1/partitions/alice/members/alice-assistant",
            java.util.Map.of("role", "MEMBER"),
            ALICE.token());
    assertThat(granted.statusCode()).as(granted.body()).isEqualTo(200);

    var implicit =
        send(
            "POST",
            "/api/v1/memories",
            remember("alice", "The agent's own note.", "authority", "AGENT"),
            ASSISTANT.token());
    assertThat(implicit.statusCode()).as(implicit.body()).isEqualTo(201);
    assertThat(data(implicit).path("agentId").asString())
        .as("an agent credential writes as itself without naming agentId")
        .isEqualTo("alice-assistant");

    var outside =
        send(
            "POST",
            "/api/v1/memories",
            remember("bob", "The agent reaching Bob.", "authority", "AGENT"),
            ASSISTANT.token());
    assertThat(outside.statusCode()).as("a partition outside the agent's allowlist").isEqualTo(403);
  }

  @Test
  void aCredentialReachesOnlyItsTenants() throws Exception {
    var cross =
        send(
            "POST",
            "/api/v1/memories/search",
            Map.of("userId", "gina", "namespace", "acme", "query", "anything", "limit", 5),
            GINA.token());
    assertThat(cross.statusCode()).as("a Globex credential naming acme").isEqualTo(403);

    var own =
        send(
            "POST",
            "/api/v1/memories",
            remember("gina", "Gina runs Globex payroll."),
            GINA.token());
    assertThat(own.statusCode()).as(own.body()).isEqualTo(201);
    assertThat(data(own).path("namespace").asString()).isEqualTo("globex");

    var ambiguous =
        send("POST", "/api/v1/memories", remember("mo", "Mo works for both."), MULTI.token());
    assertThat(ambiguous.statusCode())
        .as("no namespace named by a credential holding two tenants")
        .isEqualTo(400);
    var named =
        send(
            "POST",
            "/api/v1/memories",
            remember("mo", "Mo works for both.", "namespace", "globex"),
            MULTI.token());
    assertThat(named.statusCode()).as(named.body()).isEqualTo(201);
  }

  @Test
  void sourceAndAuthorityAreBoundToTheCredential() throws Exception {
    var claimed =
        send(
            "POST",
            "/api/v1/memories",
            remember("alice", "From Slack, says Alice.", "source", "slack"),
            ALICE.token());
    assertThat(claimed.statusCode()).as("a source Alice's entry does not list").isEqualTo(403);

    var connector =
        send(
            "POST",
            "/api/v1/memories",
            remember("ch-general", "Standup moved to 10:00.", "source", "slack"),
            SLACK.token());
    assertThat(connector.statusCode()).as(connector.body()).isEqualTo(201);

    var outside =
        send(
            "POST",
            "/api/v1/memories",
            remember("alice", "The connector writing Alice's segment.", "source", "slack"),
            SLACK.token());
    assertThat(outside.statusCode()).as("a partition outside the connector's ch-*").isEqualTo(403);

    var authority =
        send(
            "POST",
            "/api/v1/memories",
            remember("bob", "Bob as a verifier.", "authority", "VERIFIER"),
            BOB.token());
    assertThat(authority.statusCode()).as("an authority Bob's entry does not list").isEqualTo(403);
  }

  @Test
  void authorFieldsAreRefused() throws Exception {
    for (var key : List.of("author", "writer", "authorRoles")) {
      var answer =
          send(
              "POST",
              "/api/v1/memories",
              remember("alice", "Attributed by the request.", key, "mallory"),
              ALICE.token());
      assertThat(answer.statusCode()).as(key).isEqualTo(400);
    }
  }

  @Test
  void onlyALiveEntryOfThePrincipalsFileAuthenticates() throws Exception {
    assertThat(send("GET", "/api/v1/config", null, null).statusCode()).isEqualTo(401);
    assertThat(
            send("GET", "/api/v1/config", null, "memory-server-test-token-0123456789abcdef")
                .statusCode())
        .as("the bootstrap token is not a credential in principals mode")
        .isEqualTo(401);
    assertThat(
            send("GET", "/api/v1/config", null, ALICE.token().replace("-secret-", "-guess-"))
                .statusCode())
        .as("the right key id with the wrong secret")
        .isEqualTo(401);
    assertThat(send("GET", "/api/v1/config", null, "mem_nokey").statusCode()).isEqualTo(401);
    assertThat(send("GET", "/api/v1/config", null, EXPIRED.token()).statusCode())
        .as("an entry past its notAfter")
        .isEqualTo(401);
    var refused = send("GET", "/api/v1/whoami", null, EXPIRED.token());
    assertThat(refused.body()).as("a refusal says nothing").isEmpty();
  }

  @Test
  void whoamiAndConfigReportTheResolvedBindingWithoutTheSecret() throws Exception {
    var whoami = send("GET", "/api/v1/whoami", null, ALICE.token());
    assertThat(whoami.statusCode()).as(whoami.body()).isEqualTo(200);
    var me = data(whoami);
    assertThat(me.path("identity").asString()).isEqualTo("credential");
    assertThat(me.path("principal").asString()).isEqualTo("alice");
    assertThat(me.path("type").asString()).isEqualTo("USER");
    assertThat(me.path("keyId").asString()).isEqualTo("aliceKey0001");
    assertThat(me.path("tenants").toString()).isEqualTo("[\"acme\"]");
    assertThat(me.path("agents").toString()).isEqualTo("[\"alice-assistant\"]");
    assertThat(me.path("roles").toString()).isEqualTo("[]");
    assertThat(whoami.body()).doesNotContain(ALICE.token().substring(17));
    assertThat(whoami.body()).doesNotContain((String) ALICE.fields().get("secretSha256"));

    var config = send("GET", "/api/v1/config", null, ALICE.token());
    assertThat(config.statusCode()).isEqualTo(200);
    var reported = data(config);
    assertThat(reported.path("auth").asString()).isEqualTo("principals");
    assertThat(reported.path("identity").asString()).isEqualTo("credential");
    assertThat(reported.path("identityPrincipalsFile").asString()).isEqualTo(file.toString());
    assertThat(reported.path("callerPrincipal").asString()).isEqualTo("alice");
    assertThat(reported.path("callerTenants").asString()).isEqualTo("acme");
    assertThat(config.body()).doesNotContain(ALICE.token().substring(17));
  }

  /**
   * Polls until a request answers {@code expected}, for at most five seconds: the server re-reads
   * the principals file at most once per check interval, so a change shows on a later request.
   */
  int eventually(String token, int expected) throws Exception {
    var deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
    int status;
    do {
      status = send("GET", "/api/v1/whoami", null, token).statusCode();
      if (status == expected) {
        return status;
      }
      Thread.sleep(100);
    } while (System.nanoTime() < deadline);
    return status;
  }

  /** {@code identityReloadError} on {@code /config}, polled until it satisfies {@code test}. */
  String reloadError(java.util.function.Predicate<String> test) throws Exception {
    var deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
    String value;
    do {
      value =
          data(send("GET", "/api/v1/config", null, ALICE.token()))
              .path("identityReloadError")
              .asString();
      if (test.test(value)) {
        return value;
      }
      Thread.sleep(100);
    } while (System.nanoTime() < deadline);
    return value;
  }

  static List<Map<String, Object>> withCarolRevoked() {
    var revoked = new ArrayList<Map<String, Object>>();
    for (var e : ALL) {
      var copy = new LinkedHashMap<>(e.fields());
      if (e == CAROL) {
        copy.put("revoked", true);
      }
      revoked.add(copy);
    }
    return revoked;
  }

  @Test
  void aRevokedEntryIsRefusedWithoutARestartAndABrokenFileRefusesEveryToken() throws Exception {
    assertThat(send("GET", "/api/v1/whoami", null, CAROL.token()).statusCode()).isEqualTo(200);

    write(file, withCarolRevoked());
    assertThat(eventually(CAROL.token(), 401)).as("revoked in the file, no restart").isEqualTo(401);

    Files.writeString(file, "{ not json");
    assertThat(eventually(ALICE.token(), 401))
        .as("a change that does not parse may hide a revocation: every token is refused")
        .isEqualTo(401);
    assertThat(send("GET", "/api/v1/whoami", null, CAROL.token()).statusCode()).isEqualTo(401);

    write(file, fields(ALL));
    assertThat(eventually(CAROL.token(), 200)).as("restored").isEqualTo(200);
    assertThat(send("GET", "/api/v1/whoami", null, ALICE.token()).statusCode()).isEqualTo(200);
  }

  @Test
  void aSwapThatIsRefusedForItsPermissionsStillRevokesAndAChmodLoadsIt() throws Exception {
    assertThat(eventually(CAROL.token(), 200)).isEqualTo(200);
    // The atomic swap an operator's tooling does, under the default umask: a 0644 temp file
    // renamed over the 0600 one, revoking Carol.
    var partial = file.resolveSibling("swap.partial");
    Files.deleteIfExists(partial);
    Files.writeString(partial, JSON.writeValueAsString(Map.of("principals", withCarolRevoked())));
    Files.setPosixFilePermissions(partial, PosixFilePermissions.fromString("rw-r--r--"));
    Files.move(
        partial,
        file,
        java.nio.file.StandardCopyOption.REPLACE_EXISTING,
        java.nio.file.StandardCopyOption.ATOMIC_MOVE);

    assertThat(eventually(CAROL.token(), 401))
        .as("a refused file that revokes Carol does not leave her live")
        .isEqualTo(401);
    assertThat(reloadError(e -> e.contains("rw-r--r--")))
        .as("the refusal is on /config, to a credential the refused file does not touch")
        .contains("rw-r--r--");

    Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
    assertThat(reloadError(e -> e.equals("none"))).as("chmod 600 loads the file").isEqualTo("none");
    assertThat(send("GET", "/api/v1/whoami", null, CAROL.token()).statusCode()).isEqualTo(401);

    write(file, fields(ALL));
    assertThat(eventually(CAROL.token(), 200)).as("restored").isEqualTo(200);
  }

  @Test
  void theToolCatalogIsNarrowedLikeAnyOtherRoute() throws Exception {
    var bobs =
        send(
            "POST",
            "/api/v1/memories/tools/memory_search",
            Map.of("userId", "bob", "query", "locker code"),
            ALICE.token());
    assertThat(bobs.statusCode())
        .as("a tool call naming Bob with Alice's credential")
        .isEqualTo(403);
    assertThat(withoutTimestamp(bobs)).contains("partition").doesNotContain("4417");

    var own =
        send(
            "POST",
            "/api/v1/memories/tools/memory_search",
            Map.of("userId", "alice", "query", "tea"),
            ALICE.token());
    assertThat(own.statusCode())
        .as("the caller's own partition, in the credential's tenant (acme, not the server's)")
        .isEqualTo(200);

    var foreignAgent =
        send(
            "POST",
            "/api/v1/memories/tools/memory_search",
            Map.of("userId", "alice", "agentId", "bob-assistant", "query", "tea"),
            ALICE.token());
    assertThat(foreignAgent.statusCode()).isEqualTo(403);
    assertThat(foreignAgent.body()).contains("agent");
  }

  /**
   * The projection's write path (#15, {@code POST /api/v1/projection/sync}) is narrowed like every
   * other route: its user, agent and namespace against the credential, and its {@code FILE_EDIT}
   * authority, which every edit it admits carries, against the credential's authorities.
   */
  @Test
  void theProjectionSyncIsNarrowedLikeAnyOtherRoute() throws Exception {
    var asBob =
        send(
            "POST",
            "/api/v1/projection/sync",
            Map.of("userId", "bob", "files", Map.of()),
            FRAN.token());
    assertThat(asBob.statusCode())
        .as("syncing Bob's projection with Fran's credential")
        .isEqualTo(403);

    var foreignAgent =
        send(
            "POST",
            "/api/v1/projection/sync",
            Map.of("userId", "fran", "agentId", "bob-assistant", "files", Map.of()),
            FRAN.token());
    assertThat(foreignAgent.statusCode()).isEqualTo(403);

    var otherTenant =
        send(
            "POST",
            "/api/v1/projection/sync",
            Map.of("userId", "fran", "namespace", "globex", "files", Map.of()),
            FRAN.token());
    assertThat(otherTenant.statusCode()).isEqualTo(403);

    var noFileEdit =
        send(
            "POST",
            "/api/v1/projection/sync",
            Map.of("userId", "alice", "files", Map.of()),
            ALICE.token());
    assertThat(noFileEdit.statusCode())
        .as("Alice's credential lists no FILE_EDIT authority")
        .isEqualTo(403);
    assertThat(noFileEdit.body()).contains("FILE_EDIT");

    var own =
        send(
            "POST",
            "/api/v1/projection/sync",
            Map.of("userId", "fran", "files", Map.of()),
            FRAN.token());
    assertThat(own.statusCode()).as(own.body()).isEqualTo(200);
  }

  /** The agent-type views (#40, {@code /api/v1/views/*}) are narrowed like every other route. */
  @Test
  void theAgentTypeViewsAreNarrowedLikeAnyOtherRoute() throws Exception {
    for (var view : List.of("tasks", "tasks/ready", "skills", "decisions", "identity")) {
      var asBob = send("GET", "/api/v1/views/" + view + "?userId=bob", null, ALICE.token());
      assertThat(asBob.statusCode()).as(view + " as Bob with Alice's credential").isEqualTo(403);
      var foreignAgent =
          send(
              "GET",
              "/api/v1/views/" + view + "?userId=alice&agentId=bob-assistant",
              null,
              ALICE.token());
      assertThat(foreignAgent.statusCode()).as(view + " through another's agent").isEqualTo(403);
      var otherTenant =
          send(
              "GET",
              "/api/v1/views/" + view + "?userId=alice&namespace=globex",
              null,
              ALICE.token());
      assertThat(otherTenant.statusCode()).as(view + " in another tenant").isEqualTo(403);
      var own = send("GET", "/api/v1/views/" + view + "?userId=alice", null, ALICE.token());
      assertThat(own.statusCode()).as(view + ": " + own.body()).isEqualTo(200);
    }
  }

  /**
   * The predicate consolidation routes (#54) are narrowed like every other route, and a revert,
   * which writes under the user's own authority ({@code HUMAN}), needs a credential that lists it.
   */
  @Test
  void thePredicateConsolidationRoutesAreNarrowedLikeAnyOtherRoute() throws Exception {
    var base = "/api/v1/memories/predicates/consolidation";
    assertThat(send("GET", base + "?userId=bob", null, ALICE.token()).statusCode())
        .as("Bob's plan with Alice's credential")
        .isEqualTo(403);
    assertThat(
            send("GET", base + "?userId=alice&namespace=globex", null, ALICE.token()).statusCode())
        .isEqualTo(403);
    assertThat(
            send("GET", base + "?userId=alice&agentId=bob-assistant", null, ALICE.token())
                .statusCode())
        .isEqualTo(403);
    var own = send("GET", base + "?userId=alice", null, ALICE.token());
    assertThat(own.statusCode()).as(own.body()).isEqualTo(200);

    assertThat(send("POST", base + "/review", Map.of("userId", "bob"), ALICE.token()).statusCode())
        .as("queueing Bob's plan with Alice's credential")
        .isEqualTo(403);
    assertThat(
            send("POST", base + "/no-such-plan/revert", Map.of("userId", "bob"), ALICE.token())
                .statusCode())
        .as("reverting in Bob's segment with Alice's credential")
        .isEqualTo(403);

    var noHuman =
        send("POST", base + "/no-such-plan/revert", Map.of("userId", "fran"), FRAN.token());
    assertThat(noHuman.statusCode())
        .as("Fran's credential lists no HUMAN authority: refused before the plan is looked up")
        .isEqualTo(403);
    assertThat(noHuman.body()).contains("HUMAN");
    assertThat(
            send("POST", base + "/no-such-plan/revert", Map.of("userId", "alice"), ALICE.token())
                .statusCode())
        .as("Alice may revert in her own segment; no record carries the plan id")
        .isEqualTo(404);
  }

  @Test
  void theProjectionIsNarrowedLikeAnyOtherRoute() throws Exception {
    var stored =
        send(
            "POST",
            "/api/v1/memories",
            remember("alice", "Alice reads on Sundays."),
            ALICE.token());
    assertThat(stored.statusCode()).as(stored.body()).isEqualTo(201);

    for (var path : List.of("/api/v1/projection", "/api/v1/projection/MEMORY.md")) {
      var bobs = send("GET", path + "?userId=bob", null, ALICE.token());
      assertThat(bobs.statusCode()).as(path + " naming Bob").isEqualTo(403);
      assertThat(withoutTimestamp(bobs)).doesNotContain("4417");

      var foreignAgent =
          send("GET", path + "?userId=alice&agentId=bob-assistant", null, ALICE.token());
      assertThat(foreignAgent.statusCode()).as(path + " through Bob's agent").isEqualTo(403);

      var foreignTenant = send("GET", path + "?userId=alice&namespace=globex", null, ALICE.token());
      assertThat(foreignTenant.statusCode()).as(path + " in another tenant").isEqualTo(403);

      var own = send("GET", path + "?userId=alice", null, ALICE.token());
      assertThat(own.statusCode()).as(path + " of the caller's own partition").isEqualTo(200);
    }
  }

  @Test
  void theToolCatalogRefusesACredentialOfSeveralTenantsNoneTheServers() throws Exception {
    // Mo holds acme and globex; the server's memory.server.tenant is the default, "default".
    var answer =
        send(
            "POST",
            "/api/v1/memories/tools/memory_search",
            Map.of("userId", "mo", "query", "anything"),
            MULTI.token());
    assertThat(answer.statusCode()).as(answer.body()).isEqualTo(400);
    assertThat(answer.body()).contains("several tenants");
  }

  @Test
  void outsideAnyRequestThePrincipalsModeRefusesRatherThanAsserting() {
    assertThatThrownBy(com.integrallis.memory.server.access.RequestIdentity::current)
        .isInstanceOf(com.integrallis.memory.server.access.IdentityRefused.class);
  }

  @Test
  void principalsModeRefusesToStartWithoutAUsableFile() throws Exception {
    assertThatThrownBy(
            () -> boot("--memory.server.token=", "--memory.server.auth=principals").close())
        .hasStackTraceContaining("memory.server.principals.file");

    var open = temp.resolve("open.json");
    write(open, fields(List.of(ALICE)));
    Files.setPosixFilePermissions(open, PosixFilePermissions.fromString("rw-r--r--"));
    assertThatThrownBy(
            () ->
                boot(
                        "--memory.server.token=",
                        "--memory.server.auth=principals",
                        "--memory.server.principals.file=" + open)
                    .close())
        .hasStackTraceContaining("rw-r--r--");

    assertThatThrownBy(
            () ->
                boot("--memory.server.auth=principals", "--memory.server.principals.file=" + file)
                    .close())
        .as("a bootstrap token configured beside principals")
        .hasStackTraceContaining("memory.server.token");

    assertThatThrownBy(
            () ->
                boot(
                        "--memory.server.token=",
                        "--memory.server.auth=principals",
                        "--memory.server.principals.file=" + file,
                        "--memory.server.identity=asserted")
                    .close())
        .as("asserted identity contradicts principals")
        .hasStackTraceContaining("memory.server.identity");
  }

  @Test
  void tieredWindowsRemainBoundToTheAuthenticatedPrincipal() throws Exception {
    var added =
        send(
            "POST",
            "/api/v1/memories",
            remember("alice", "Tiered credential source"),
            ALICE.token());
    assertThat(added.statusCode()).isEqualTo(201);
    var id = data(added).path("id").asString();
    var packed =
        send(
            "POST",
            "/api/v1/memories/context/tiered",
            Map.of(
                "userId", "alice", "query", "Tiered credential source", "requiredIds", List.of(id)),
            ALICE.token());
    assertThat(packed.statusCode()).as(packed.body()).isEqualTo(200);
    var window = data(packed).path("windowId").asString();
    var request = Map.of("userId", "alice", "windowId", window, "memoryId", id);
    assertThat(send("POST", "/api/v1/memories/context/expand", request, ALICE.token()).statusCode())
        .isEqualTo(200);
    var denied = send("POST", "/api/v1/memories/context/expand", request, BOB.token());
    assertThat(denied.statusCode()).isEqualTo(404);
    assertThat(withoutTimestamp(denied)).doesNotContain("Tiered credential source", id, window);
    assertThat(
            send(
                    "POST",
                    "/api/v1/memories/context/tiered",
                    Map.of("userId", "alice", "query", "Tiered credential source"),
                    BOB.token())
                .statusCode())
        .isEqualTo(403);
  }
}
