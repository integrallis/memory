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

import static com.integrallis.memory.server.CredentialIdentityHttpTest.boot;
import static com.integrallis.memory.server.CredentialIdentityHttpTest.entry;
import static com.integrallis.memory.server.CredentialIdentityHttpTest.fields;
import static com.integrallis.memory.server.CredentialIdentityHttpTest.write;
import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.server.CredentialIdentityHttpTest.Entry;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The partition and the person apart over REST, slice S2 of #457
 * (docs/proposals/credential-identity.md sections 4.3 and 5), over a real socket against the server
 * booted as it is packaged, once with per-principal credentials and once with the bootstrap token.
 *
 * <p>{@code scope} names the partition and {@code userId} is its alias: a request naming both with
 * different values is a 400 on every route that takes them, in either mode, body or query. {@code
 * actingFor} is taken only from a service credential, for a user its {@code actsFor} lists.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ScopeAndActingForHttpTest {

  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final HttpClient HTTP =
      HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

  /** The bootstrap token of the token-mode server. */
  private static final String TOKEN = "s2-bootstrap-token-0123456789abcdefghijklmnopqrstuvwxyz";

  static final Entry ALICE =
      entry(
          "s2Alice00001",
          "alice",
          "user",
          Map.of(
              "tenants",
              List.of("acme"),
              "authorities",
              List.of("HUMAN", "PIPELINE"),
              "sources",
              List.of("ci")));

  /** A Slack-like connector: writes in its channels, for the two people it lists. */
  static final Entry SLACK =
      entry(
          "s2Slack00001",
          "slack-connector",
          "service",
          Map.of(
              "tenants",
              List.of("acme"),
              "partitions",
              List.of("ch-*"),
              "actsFor",
              List.of("tom", "priya"),
              "capabilities",
              List.of("membership:admin"),
              "sources",
              List.of("slack"),
              "authorities",
              List.of("HUMAN")));

  @TempDir static Path temp;

  private ConfigurableApplicationContext principals;
  private ConfigurableApplicationContext token;

  @BeforeAll
  void start() throws Exception {
    var file = temp.resolve("principals.json");
    write(file, fields(List.of(ALICE, SLACK)));
    principals =
        boot(
            "--memory.server.token=",
            "--memory.server.auth=principals",
            "--memory.server.principals.file=" + file,
            "--memory.server.data-dir=" + temp.resolve("principals-data"),
            "--memory.server.events.enabled=true");
    token =
        boot(
            "--memory.server.token=" + TOKEN,
            "--memory.server.data-dir=" + temp.resolve("token-data"),
            "--memory.server.events.enabled=true");
  }

  @AfterAll
  void stop() {
    for (var app : new ConfigurableApplicationContext[] {principals, token}) {
      if (app != null) {
        app.close();
      }
    }
  }

  static HttpResponse<String> send(
      ConfigurableApplicationContext app, String method, String path, Object body, String bearer)
      throws Exception {
    var port = ((WebServerApplicationContext) app).getWebServer().getPort();
    var builder =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .timeout(Duration.ofSeconds(60))
            .header("Authorization", "Bearer " + bearer);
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

  static Map<String, Object> body(Object... pairs) {
    var body = new LinkedHashMap<String, Object>();
    for (var i = 0; i < pairs.length; i += 2) {
      body.put((String) pairs[i], pairs[i + 1]);
    }
    return body;
  }

  static Map<String, Object> remember(String text, Object... identity) {
    var body = body(identity);
    body.put("memoryType", "semantic");
    body.put("text", text);
    body.put("authority", "HUMAN");
    return body;
  }

  static Map<String, Object> event(Object... identity) {
    var body = body(identity);
    body.putAll(
        body(
            "source", "ci",
            "subject", "issue-17",
            "predicate", "status.*",
            "reason", "corrected",
            "authority", "PIPELINE"));
    return body;
  }

  @Test
  void aUserIdAndAScopeThatDisagreeAreRefusedWith400InEitherMode() throws Exception {
    for (var mode : List.of("principals", "token")) {
      var app = mode.equals("principals") ? principals : token;
      var bearer = mode.equals("principals") ? ALICE.token() : TOKEN;

      var write =
          send(
              app,
              "POST",
              "/api/v1/memories",
              remember("The release train leaves Thursday.", "userId", "alice", "scope", "bob"),
              bearer);
      assertThat(write.statusCode()).as(mode + " write: " + write.body()).isEqualTo(400);
      assertThat(write.body()).contains("userId is an alias of scope");

      var search =
          send(
              app,
              "POST",
              "/api/v1/memories/search",
              body("userId", "alice", "scope", "bob", "query", "release train", "limit", 5),
              bearer);
      assertThat(search.statusCode()).as(mode + " search: " + search.body()).isEqualTo(400);

      var records = send(app, "GET", "/api/v1/records?userId=alice&scope=bob", null, bearer);
      assertThat(records.statusCode()).as(mode + " records: " + records.body()).isEqualTo(400);
      assertThat(records.body()).contains("userId is an alias of scope");

      // A handler-checked body (#244): the event route reads its own keys.
      var closing =
          send(app, "POST", "/api/v1/events", event("userId", "alice", "scope", "bob"), bearer);
      assertThat(closing.statusCode()).as(mode + " event: " + closing.body()).isEqualTo(400);

      var preview =
          send(
              app,
              "POST",
              "/api/v1/memories/forget/preview",
              body("userId", "alice", "scope", "bob", "type", "semantic"),
              bearer);
      assertThat(preview.statusCode()).as(mode + " forget: " + preview.body()).isEqualTo(400);

      // Nothing was written by the refused request.
      var after = send(app, "GET", "/api/v1/records?userId=alice", null, bearer);
      assertThat(after.statusCode()).isEqualTo(200);
      assertThat(after.body()).doesNotContain("release train leaves Thursday");
    }
  }

  @Test
  void scopeNamesThePartitionAndUserIdIsItsAlias() throws Exception {
    for (var mode : List.of("principals", "token")) {
      var app = mode.equals("principals") ? principals : token;
      var bearer = mode.equals("principals") ? ALICE.token() : TOKEN;

      var written =
          send(
              app,
              "POST",
              "/api/v1/memories",
              remember("Alice's desk is by the north window.", "scope", "alice"),
              bearer);
      assertThat(written.statusCode()).as(mode + ": " + written.body()).isEqualTo(201);
      assertThat(data(written).path("scope").asString()).isEqualTo("alice");
      assertThat(data(written).path("userId").asString())
          .as("the response keeps userId beside scope")
          .isEqualTo("alice");

      var same =
          send(
              app,
              "POST",
              "/api/v1/memories",
              remember("Alice takes the 8:10 train.", "userId", "alice", "scope", "alice"),
              bearer);
      assertThat(same.statusCode()).as(mode + " same value in both: " + same.body()).isEqualTo(201);

      var byScope = send(app, "GET", "/api/v1/records?scope=alice", null, bearer);
      assertThat(byScope.statusCode()).as(mode + ": " + byScope.body()).isEqualTo(200);
      assertThat(byScope.body()).contains("north window");

      var byUserId = send(app, "GET", "/api/v1/records?userId=alice", null, bearer);
      assertThat(byUserId.body()).contains("north window");

      var search =
          send(
              app,
              "POST",
              "/api/v1/memories/search",
              body("scope", "alice", "query", "desk window", "limit", 5),
              bearer);
      assertThat(search.statusCode()).as(mode + ": " + search.body()).isEqualTo(200);
      assertThat(search.body()).contains("north window");

      var turn =
          send(
              app,
              "POST",
              "/api/v1/sessions/s2-" + mode + "/messages",
              body("scope", "alice", "role", "user", "content", "Morning."),
              bearer);
      assertThat(turn.statusCode()).as(mode + ": " + turn.body()).isBetween(200, 201);
      assertThat(data(turn).path("scope").asString()).isEqualTo("alice");
    }

    var other =
        send(
            principals,
            "POST",
            "/api/v1/memories/search",
            body("scope", "bob", "query", "anything", "limit", 5),
            ALICE.token());
    assertThat(other.statusCode())
        .as("scope is narrowed against the credential exactly as userId is")
        .isEqualTo(403);
    var otherQuery = send(principals, "GET", "/api/v1/records?scope=bob", null, ALICE.token());
    assertThat(otherQuery.statusCode()).isEqualTo(403);
  }

  @Test
  void aRouteThatTakesNoUserIdTakesNeitherScopeNorActingFor() throws Exception {
    var types = send(token, "GET", "/api/v1/memories/types?scope=alice", null, TOKEN);
    assertThat(types.statusCode()).as(types.body()).isEqualTo(400);
    assertThat(types.body()).contains("[scope]");

    var acting = send(token, "GET", "/api/v1/memories/types?actingFor=tom", null, TOKEN);
    assertThat(acting.statusCode()).as(acting.body()).isEqualTo(400);
    assertThat(acting.body()).contains("actingFor");

    // Attachments give scope a meaning of their own (the partition, userId the attached
    // principal): left as they are, and actingFor is not one of their fields.
    var attach =
        send(
            token,
            "POST",
            "/api/v1/attachments",
            body("userId", "helper", "scope", "alice", "mode", "READ_ONLY", "actingFor", "tom"),
            TOKEN);
    assertThat(attach.statusCode()).as(attach.body()).isEqualTo(400);
    assertThat(attach.body()).contains("actingFor");
    var attached =
        send(
            token,
            "POST",
            "/api/v1/attachments",
            body("userId", "helper", "scope", "alice", "mode", "READ_ONLY"),
            TOKEN);
    assertThat(attached.statusCode()).as(attached.body()).isBetween(200, 201);
  }

  @Test
  void actingForIsTakenOnlyFromAServiceCredentialForAUserItLists() throws Exception {
    // Acting for someone reaches only what they reach (#459 S3): the connector mirrors #general.
    var mirrored =
        send(
            principals,
            "PUT",
            "/api/v1/partitions/ch-general/members",
            body(
                "kind",
                "SHARED",
                "entries",
                Map.of("tom", "MEMBER", "priya", "MEMBER", "slack-connector", "MEMBER")),
            SLACK.token());
    assertThat(mirrored.statusCode()).as(mirrored.body()).isEqualTo(200);
    var forTom =
        send(
            principals,
            "POST",
            "/api/v1/memories",
            remember(
                "Standup moves to 10:00 on Mondays.",
                "scope",
                "ch-general",
                "actingFor",
                "tom",
                "source",
                "slack"),
            SLACK.token());
    assertThat(forTom.statusCode()).as(forTom.body()).isEqualTo(201);
    assertThat(data(forTom).path("scope").asString()).isEqualTo("ch-general");

    var forMallory =
        send(
            principals,
            "POST",
            "/api/v1/memories",
            remember(
                "Mallory says the standup is cancelled.",
                "scope",
                "ch-general",
                "actingFor",
                "mallory",
                "source",
                "slack"),
            SLACK.token());
    assertThat(forMallory.statusCode())
        .as("a user outside the connector's actsFor: " + forMallory.body())
        .isEqualTo(403);

    var queryFor =
        send(
            principals,
            "GET",
            "/api/v1/records?scope=ch-general&actingFor=tom",
            null,
            SLACK.token());
    assertThat(queryFor.statusCode()).as(queryFor.body()).isEqualTo(200);
    assertThat(queryFor.body()).contains("Standup moves").doesNotContain("Mallory");
    var queryMallory =
        send(
            principals,
            "GET",
            "/api/v1/records?scope=ch-general&actingFor=mallory",
            null,
            SLACK.token());
    assertThat(queryMallory.statusCode()).as(queryMallory.body()).isEqualTo(403);
    assertThat(queryMallory.body()).doesNotContain("Standup");

    // On a handler-checked body too, before the handler acts.
    var eventMallory =
        send(
            principals,
            "POST",
            "/api/v1/events",
            event("scope", "ch-general", "actingFor", "mallory"),
            SLACK.token());
    assertThat(eventMallory.statusCode()).as(eventMallory.body()).isEqualTo(403);

    var userActing =
        send(
            principals,
            "POST",
            "/api/v1/memories",
            remember("Alice speaking for herself.", "scope", "alice", "actingFor", "alice"),
            ALICE.token());
    assertThat(userActing.statusCode())
        .as("only a service credential names actingFor: " + userActing.body())
        .isEqualTo(403);

    // Under the bootstrap token the request names the user it acts for, as it names everything.
    var asserted =
        send(
            token,
            "POST",
            "/api/v1/memories",
            remember(
                "Standup moves to 10:00 on Mondays.", "scope", "ch-general", "actingFor", "tom"),
            TOKEN);
    assertThat(asserted.statusCode()).as(asserted.body()).isEqualTo(201);
  }

  static HttpResponse<String> form(
      ConfigurableApplicationContext app, String path, String form, String bearer)
      throws Exception {
    var port = ((WebServerApplicationContext) app).getWebServer().getPort();
    return HTTP.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .timeout(Duration.ofSeconds(60))
            .header("Authorization", "Bearer " + bearer)
            .header("Content-Type", "application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString(form))
            .build(),
        HttpResponse.BodyHandlers.ofString());
  }

  @Test
  void aFormBodyIsCheckedAsTheQueryIs() throws Exception {
    // A form body's fields are request parameters too (review of #673): the disagreement and the
    // acting-for check hold for them, though the unknown-parameter check leaves forms to the route.
    var conflict =
        form(
            principals,
            "/api/v1/sessions/s2-form/promote?userId=alice",
            "scope=ch-general",
            ALICE.token());
    assertThat(conflict.statusCode()).as(conflict.body()).isEqualTo(400);
    assertThat(conflict.body()).contains("userId is an alias of scope");

    var acting =
        form(
            principals,
            "/api/v1/sessions/s2-form/promote?userId=alice",
            "actingFor=tom",
            ALICE.token());
    assertThat(acting.statusCode())
        .as("only a service credential names actingFor: " + acting.body())
        .isEqualTo(403);
  }

  @Test
  void aUserIdThatIsNotAStringBesideAScopeIsRefused() throws Exception {
    for (var app : List.of(principals, token)) {
      var bearer = app == principals ? ALICE.token() : TOKEN;
      var written =
          send(
              app,
              "POST",
              "/api/v1/memories",
              remember("Alice's numeric alias.", "userId", 7, "scope", "alice"),
              bearer);
      assertThat(written.statusCode()).as(written.body()).isEqualTo(400);
    }
  }

  @Test
  void aRepeatedPartitionOrActingForParameterIsRefused() throws Exception {
    // The refusal names the field the request repeated (#681): a scope read as userId is a scope.
    var repeated = new LinkedHashMap<String, String>();
    repeated.put("userId=alice&scope=alice&scope=ch-general", "scope");
    repeated.put("scope=alice&scope=ch-general", "scope");
    repeated.put("scope=alice&scope=alice", "scope");
    repeated.put("userId=alice&userId=ch-general", "userId");
    repeated.put("userId=alice&actingFor=tom&actingFor=priya", "actingFor");
    for (var entry : repeated.entrySet()) {
      var query = entry.getKey();
      var answer = send(token, "GET", "/api/v1/records?" + query, null, TOKEN);
      assertThat(answer.statusCode()).as(query + ": " + answer.body()).isEqualTo(400);
      assertThat(answer.body())
          .as(query)
          .contains(entry.getValue() + " is named more than once")
          .doesNotContain(
              (entry.getValue().equals("userId") ? "scope" : "userId")
                  + " is named more than once");
    }
  }

  /**
   * #681: a JSON body that repeats {@code userId}, {@code scope} or {@code actingFor} is refused,
   * not read last-wins: {@code {"scope":"ch-general","scope":"alice"}} was stored in alice, the
   * value checked being the last one while a reader of the body may take the first.
   */
  @Test
  void aRepeatedPartitionOrActingForBodyKeyIsRefused() throws Exception {
    var write = "{\"memoryType\":\"semantic\",\"text\":\"Twice named.\",\"authority\":\"HUMAN\",";
    var cases = new LinkedHashMap<String, String>();
    cases.put(write + "\"scope\":\"ch-general\",\"scope\":\"alice\"}", "scope");
    cases.put(write + "\"scope\":\"alice\",\"scope\":\"alice\"}", "scope");
    cases.put(write + "\"userId\":\"ch-general\",\"userId\":\"alice\"}", "userId");
    cases.put(
        write + "\"userId\":\"alice\",\"actingFor\":\"tom\",\"actingFor\":\"priya\"}", "actingFor");
    for (var entry : cases.entrySet()) {
      var answer = sendRaw(token, "POST", "/api/v1/memories", entry.getKey(), TOKEN);
      assertThat(answer.statusCode()).as(entry.getKey() + ": " + answer.body()).isEqualTo(400);
      assertThat(answer.body()).contains(entry.getValue() + " is named more than once");
    }
    // A record body, a map body checked by its handler (the tool catalog), and a search alike.
    var search =
        sendRaw(
            token,
            "POST",
            "/api/v1/memories/search",
            "{\"query\":\"twice\",\"userId\":\"ch-general\",\"userId\":\"alice\"}",
            TOKEN);
    assertThat(search.statusCode()).as(search.body()).isEqualTo(400);
    assertThat(search.body()).contains("userId is named more than once");
    var tool =
        sendRaw(
            token,
            "POST",
            "/api/v1/memories/tools/memory_search",
            "{\"query\":\"twice\",\"userId\":\"ch-general\",\"userId\":\"alice\"}",
            TOKEN);
    assertThat(tool.statusCode()).as(tool.body()).isEqualTo(400);
    assertThat(tool.body()).contains("userId is named more than once");
    // Nothing was stored in either partition.
    for (var partition : List.of("alice", "ch-general")) {
      var stored = send(token, "GET", "/api/v1/records?userId=" + partition, null, TOKEN);
      assertThat(stored.body()).as(partition).doesNotContain("Twice named.");
    }
    // Named once, the same search is answered.
    var once =
        sendRaw(
            token,
            "POST",
            "/api/v1/memories/search",
            "{\"query\":\"twice\",\"userId\":\"alice\"}",
            TOKEN);
    assertThat(once.statusCode()).as(once.body()).isEqualTo(200);
  }

  /**
   * #681: the tool catalog is the exception docs/rest-api.md names. Its tools keep their {@code
   * userId} parameter (proposal section 5), so {@code scope} and {@code actingFor} are unknown
   * fields there.
   */
  @Test
  void theToolCatalogTakesNeitherScopeNorActingFor() throws Exception {
    for (var field : List.of("scope", "actingFor")) {
      var answer =
          send(
              token,
              "POST",
              "/api/v1/memories/tools/memory_search",
              body("userId", "alice", field, "alice", "query", "release train"),
              TOKEN);
      assertThat(answer.statusCode()).as(field + ": " + answer.body()).isEqualTo(400);
      assertThat(answer.body()).as(field).contains("unknown").contains(field);
    }
  }

  static HttpResponse<String> sendRaw(
      ConfigurableApplicationContext app, String method, String path, String json, String bearer)
      throws Exception {
    var port = ((WebServerApplicationContext) app).getWebServer().getPort();
    return HTTP.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .timeout(Duration.ofSeconds(60))
            .header("Authorization", "Bearer " + bearer)
            .header("Content-Type", "application/json")
            .method(method, HttpRequest.BodyPublishers.ofString(json))
            .build(),
        HttpResponse.BodyHandlers.ofString());
  }

  @Test
  void theAttachmentListTakesNoScopeBecauseItsUserIdIsThePrincipalNotAPartition() throws Exception {
    // On attachments scope is the partition and userId the attached principal (the POST); the list
    // names a principal only, so scope is not an alias of its userId (review of #673).
    var list = send(token, "GET", "/api/v1/attachments?scope=helper", null, TOKEN);
    assertThat(list.statusCode()).as(list.body()).isEqualTo(400);
    assertThat(list.body()).contains("scope");
    var acting = send(token, "GET", "/api/v1/attachments?userId=helper&actingFor=tom", null, TOKEN);
    assertThat(acting.statusCode()).as(acting.body()).isEqualTo(400);
    var own = send(token, "GET", "/api/v1/attachments?userId=helper", null, TOKEN);
    assertThat(own.statusCode()).as(own.body()).isEqualTo(200);
  }
}
