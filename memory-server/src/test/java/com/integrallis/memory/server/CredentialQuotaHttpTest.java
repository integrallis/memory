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
import static com.integrallis.memory.server.ScopeAndActingForHttpTest.body;
import static com.integrallis.memory.server.ScopeAndActingForHttpTest.remember;
import static com.integrallis.memory.server.ScopeAndActingForHttpTest.send;
import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.server.CredentialIdentityHttpTest.Entry;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.spec.McpSchema;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;

/** #725: a credential spends its principal's quota, not every writer's shared partition quota. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class CredentialQuotaHttpTest {

  private static final Entry ADMIN = IngestOnlyRefusalsHttpTest.SLACK;
  private static final Entry TOM =
      entry(
          "q725Tom00001",
          "u-tom",
          "user",
          Map.of(
              "tenants",
              List.of("acme"),
              "partitions",
              List.of("ch-*"),
              "authorities",
              List.of("HUMAN", "AGENT_TOOL")));
  private static final Entry IMPORTER = importer("q725Import01", "history-importer");
  private static final Entry ROTATED = importer("q725Rotate01", "history-importer");
  private static final Entry OTHER = importer("q725Other001", "other-importer");

  private static Entry importer(String key, String principal) {
    return entry(
        key,
        principal,
        "service",
        Map.of(
            "tenants", List.of("acme"),
            "partitions", List.of("ch-*", "u-tom"),
            "actsFor", List.of("*"),
            "agents", List.of("*"),
            "capabilities", List.of("ingest"),
            "authorities", List.of("HUMAN", "AGENT")));
  }

  @TempDir static Path temp;
  private ConfigurableApplicationContext app;

  @BeforeAll
  void start() throws Exception {
    var file = temp.resolve("principals.json");
    write(file, fields(List.of(ADMIN, TOM, IMPORTER, ROTATED, OTHER)));
    app =
        boot(
            "--memory.server.token=",
            "--memory.server.auth=principals",
            "--memory.server.principals.file=" + file,
            "--memory.server.data-dir=" + temp.resolve("data"),
            "--memory.server.mcp.enabled=true",
            "--memory.server.admission.quota.max-per-writer=2");
  }

  @AfterAll
  void stop() {
    if (app != null) {
      app.close();
    }
  }

  private HttpResponse<String> store(String scope, String text, Entry caller) throws Exception {
    return send(app, "POST", "/api/v1/memories", remember(text, "scope", scope), caller.token());
  }

  private static void status(HttpResponse<String> response, int expected) {
    assertThat(response.statusCode()).as(response.body()).isEqualTo(expected);
  }

  @Test
  void aFullImporterCannotSpendTheMembersOrAnotherImportersQuota() throws Exception {
    var scope = "ch-independent";
    status(
        send(
            app,
            "PUT",
            "/api/v1/partitions/" + scope + "/members/u-tom",
            body("role", "MEMBER"),
            ADMIN.token()),
        200);
    status(store(scope, "Imported: lunch starts at noon.", IMPORTER), 201);
    status(store(scope, "Imported: the meeting is upstairs.", IMPORTER), 201);
    status(store(scope, "Imported: the entrance is locked.", IMPORTER), 429);
    status(store(scope, "Tom prefers email.", TOM), 201);
    status(store(scope, "Tom works in Lisbon.", TOM), 201);
    status(store(scope, "Tom enjoys chess.", TOM), 429);
    status(store(scope, "Other import: Friday is a holiday.", OTHER), 201);
    status(store(scope, "Other import: the office has moved.", OTHER), 201);
    status(store(scope, "Other import: the office is closed.", OTHER), 429);
  }

  @Test
  void anImporterCannotSpendThePartitionOwnersQuota() throws Exception {
    status(store("u-tom", "Imported: Monday is a holiday.", IMPORTER), 201);
    status(store("u-tom", "Imported: the office is upstairs.", IMPORTER), 201);
    status(store("u-tom", "Imported: the office is locked.", IMPORTER), 429);
    status(store("u-tom", "Tom prefers coffee.", TOM), 201);
  }

  @Test
  void keyRotationAndActingForDoNotResetTheAuthenticatedPrincipalsCounter() throws Exception {
    var scope = "ch-rotation";
    for (var caller : List.of(IMPORTER, ROTATED)) {
      var request = remember("Imported for " + caller.fields().get("keyId"), "scope", scope);
      request.put("actingFor", caller == IMPORTER ? "u-tom" : "u-sue");
      request.put("agentId", caller == IMPORTER ? "agent-one" : "agent-two");
      request.put("authority", caller == IMPORTER ? "HUMAN" : "AGENT");
      status(send(app, "POST", "/api/v1/memories", request, caller.token()), 201);
    }
    status(store(scope, "A third write with the old key.", IMPORTER), 429);
    status(store(scope, "A third write with the rotated key.", ROTATED), 429);
    status(
        store("ch-separate", "The same writer has capacity in another partition.", IMPORTER), 201);
  }

  @Test
  void concurrentRequestsKeepEachPrincipalsCounterExact() throws Exception {
    var start = new CountDownLatch(1);
    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var groups = new ArrayList<List<Future<Integer>>>();
      for (var caller : List.of(IMPORTER, OTHER)) {
        var writes = new ArrayList<Future<Integer>>();
        for (var i = 0; i < 6; i++) {
          var text = "Entry " + i + " from " + caller.fields().get("id");
          writes.add(
              executor.submit(
                  () -> {
                    assertThat(start.await(10, TimeUnit.SECONDS)).isTrue();
                    return store("ch-concurrent", text, caller).statusCode();
                  }));
        }
        groups.add(writes);
      }
      start.countDown();
      for (var writes : groups) {
        var statuses = new ArrayList<Integer>();
        for (var result : writes) {
          statuses.add(result.get(60, TimeUnit.SECONDS));
        }
        assertThat(statuses).containsExactlyInAnyOrder(201, 201, 429, 429, 429, 429);
      }
    }
  }

  @Test
  void restAndMcpSpendTheSameAuthenticatedWritersCounter() throws Exception {
    var scope = "ch-mcp";
    status(
        send(
            app,
            "PUT",
            "/api/v1/partitions/" + scope + "/members/u-tom",
            body("role", "MEMBER"),
            ADMIN.token()),
        200);
    status(store(scope, "Tom's first write uses REST.", TOM), 201);
    var port = ((WebServerApplicationContext) app).getWebServer().getPort();
    var transport =
        HttpClientStreamableHttpTransport.builder("http://127.0.0.1:" + port)
            .endpoint("/api/v1/mcp?namespace=acme&userId=" + scope)
            .requestBuilder(
                HttpRequest.newBuilder().header("Authorization", "Bearer " + TOM.token()))
            .build();
    try (var client = McpClient.sync(transport).requestTimeout(Duration.ofSeconds(60)).build()) {
      client.initialize();
      for (var i = 0; i < 2; i++) {
        var answer =
            client.callTool(
                McpSchema.CallToolRequest.builder("memory_store")
                    .arguments(Map.of("text", "Tom's MCP write " + i, "userId", scope))
                    .build());
        assertThat(answer.isError()).as(answer.toString()).isEqualTo(i == 1);
        var text = ((McpSchema.TextContent) answer.content().getFirst()).text();
        assertThat(text).startsWith(i == 0 ? "Stored memory " : "Not stored: quota exceeded");
      }
    }
    status(store(scope, "Tom has no capacity left on REST either.", TOM), 429);
    status(store(scope, "An importer still has its own capacity.", IMPORTER), 201);
  }

  @Test
  void updatesChargeTheCallingPrincipalInsteadOfOtherWritersInThePartition() throws Exception {
    var scope = "ch-updates";
    status(
        send(
            app,
            "PUT",
            "/api/v1/partitions/" + scope + "/members/u-tom",
            body("role", "MEMBER"),
            ADMIN.token()),
        200);
    var first = store(scope, "Tom's desk is downstairs.", TOM);
    status(first, 201);
    var id = ScopeAndActingForHttpTest.data(first).path("id").asString();
    status(store(scope, "Imported: the cafe is open.", IMPORTER), 201);
    status(store(scope, "Imported: the lift is broken.", IMPORTER), 201);
    status(
        send(
            app,
            "PUT",
            "/api/v1/memories/semantic/" + id,
            remember("Tom's desk is upstairs.", "scope", scope),
            TOM.token()),
        200);
    status(store(scope, "Tom has now used both admissions.", TOM), 429);
  }
}
