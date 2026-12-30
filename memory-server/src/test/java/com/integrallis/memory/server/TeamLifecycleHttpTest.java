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
import static com.integrallis.memory.server.ScopeAndActingForHttpTest.data;
import static com.integrallis.memory.server.ScopeAndActingForHttpTest.send;
import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.server.CredentialIdentityHttpTest.Entry;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * Authenticated team and personal partitions across erasure, without a second team store (#388).
 */
class TeamLifecycleHttpTest {
  private static final String SECRET = "team-erasure-functional-secret";
  private static final Entry ADMIN =
      entry(
          "teamAdmin001",
          "team-admin",
          "service",
          Map.of(
              "tenants",
              List.of("acme"),
              "partitions",
              List.of("team-*", "private-*"),
              "capabilities",
              List.of("membership:admin"),
              "authorities",
              List.of("HUMAN")));
  private static final Entry ALPHA = agent("teamAlpha001", "alpha");
  private static final Entry BETA = agent("teamBeta0001", "beta");
  private static final Entry OUTSIDER = agent("teamOther001", "outsider");
  @TempDir Path directory;

  private static Entry agent(String key, String identity) {
    return entry(
        key,
        identity,
        "agent",
        Map.of(
            "tenants",
            List.of("acme"),
            "partitions",
            List.of("team-*", "private-*"),
            "authorities",
            List.of("AGENT")));
  }

  private ConfigurableApplicationContext start() throws Exception {
    var credentials = directory.resolve("principals.json");
    write(credentials, fields(List.of(ADMIN, ALPHA, BETA, OUTSIDER)));
    return boot(
        "--memory.server.auth=principals",
        "--memory.server.token=",
        "--memory.server.principals.file=" + credentials,
        "--memory.server.data-dir=" + directory.resolve("data"),
        "--memory.server.facts.enabled=false",
        "--memory.server.erasure.enabled=true",
        "--memory.server.erasure.shared-secret=" + SECRET,
        "--memory.server.erasure.purge-window=PT1H",
        "--memory.server.erasure.purge-margin=PT0S");
  }

  private static void members(
      ConfigurableApplicationContext app, String scope, Map<String, String> members)
      throws Exception {
    var entries = new java.util.LinkedHashMap<>(members);
    entries.put("team-admin", "MEMBER");
    var response =
        send(
            app,
            "PUT",
            "/api/v1/partitions/" + scope + "/members",
            body("namespace", "acme", "kind", "SHARED", "entries", entries),
            ADMIN.token());
    assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
  }

  private static String remember(
      ConfigurableApplicationContext app, Entry caller, String scope, String text)
      throws Exception {
    var response =
        send(
            app,
            "POST",
            "/api/v1/memories",
            body(
                "namespace",
                "acme",
                "scope",
                scope,
                "text",
                text,
                "memoryType",
                "semantic",
                "authority",
                "AGENT"),
            caller.token());
    assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
    assertThat(data(response).path("metadata").path("author").asString())
        .isEqualTo(caller.fields().get("id"));
    return data(response).path("id").asString();
  }

  private static HttpResponse<String> recall(
      ConfigurableApplicationContext app, Entry caller, String... scopes) throws Exception {
    return send(
        app,
        "POST",
        "/api/v1/memories/search",
        body(
            "namespace",
            "acme",
            "scope",
            scopes[0],
            "scopes",
            List.of(scopes),
            "query",
            "Orchidharbor ledger",
            "limit",
            20,
            "touch",
            false),
        caller.token());
  }

  private static HttpResponse<String> erase(
      ConfigurableApplicationContext app, String scope, String requestId, String credential)
      throws Exception {
    var json =
        StructuredServerIntegrationTest.JSON.writeValueAsString(
            body(
                "tenantId",
                "acme",
                "subjectId",
                scope,
                "confirmSegment",
                "acme/" + scope,
                "requestId",
                requestId,
                "issuedBy",
                "untrusted-body",
                "dryRun",
                false));
    var request =
        HttpRequest.newBuilder(
                URI.create(
                    "http://127.0.0.1:"
                        + StructuredServerIntegrationTest.port(app)
                        + "/api/v1/admin/erasure"))
            .timeout(Duration.ofSeconds(30))
            .header("Authorization", "Bearer " + ADMIN.token())
            .header("Content-Type", "application/json")
            .header("X-Erasure-Credential", credential)
            .POST(HttpRequest.BodyPublishers.ofString(json))
            .build();
    try (var client = HttpClient.newHttpClient()) {
      return client.send(request, HttpResponse.BodyHandlers.ofString());
    }
  }

  @Test
  void agentsShareTeamNotesKeepPrivatePartitionsAndEraseOneTeamWithOneCertificate()
      throws Exception {
    try (var app = start()) {
      var team = "team-atlas";
      members(app, team, Map.of("alpha", "MEMBER", "beta", "MEMBER"));
      members(app, "private-alpha", Map.of("alpha", "MEMBER"));
      members(app, "private-beta", Map.of("beta", "MEMBER"));
      members(app, "team-beacon", Map.of("alpha", "MEMBER", "beta", "MEMBER"));
      var first = remember(app, ALPHA, team, "Orchidharbor ledger team note from Alpha.");
      var second = remember(app, BETA, team, "Orchidharbor ledger team note from Beta.");
      var alphaPrivate = remember(app, ALPHA, "private-alpha", "Orchidharbor private Alpha draft.");
      var betaPrivate = remember(app, BETA, "private-beta", "Orchidharbor private Beta draft.");
      var other = remember(app, ALPHA, "team-beacon", "Orchidharbor other team's ledger.");
      for (var agent : List.of(ALPHA, BETA)) {
        var response = recall(app, agent, team);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(response.body())
            .contains(first, second)
            .doesNotContain(alphaPrivate, betaPrivate, other);
      }
      assertThat(recall(app, BETA, "private-alpha").statusCode()).isEqualTo(403);
      assertThat(recall(app, ALPHA, "private-beta").statusCode()).isEqualTo(403);
      assertThat(recall(app, OUTSIDER, team).statusCode()).isEqualTo(403);
      var union = recall(app, ALPHA, "private-alpha", team);
      assertThat(union.statusCode()).as(union.body()).isEqualTo(200);
      assertThat(union.body()).contains(alphaPrivate, first, second).doesNotContain(betaPrivate);
      assertThat(erase(app, team, "team-erasure", "wrong").statusCode()).isEqualTo(403);
      assertThat(recall(app, BETA, team).body()).contains(first, second);
      var erased = erase(app, team, "team-erasure", SECRET);
      assertThat(erased.statusCode()).as(erased.body()).isEqualTo(200);
      assertThat(data(erased).path("recordsErased").asInt()).isEqualTo(2);
      assertThat(data(erased).path("issuedBy").asString()).isEqualTo("shared-secret-holder");
      var memory = app.getBean(Memory.class);
      var scope = MemoryScope.of("acme", team);
      assertThat(memory.engine().records(scope)).isEmpty();
      // Whole-partition erasure removes the ACL. Old members cannot read or write a new
      // incarnation.
      assertThat(recall(app, ALPHA, team).statusCode()).isEqualTo(403);
      assertThat(recall(app, BETA, team).statusCode()).isEqualTo(403);
      assertThat(recall(app, ALPHA, "private-alpha").body()).contains(alphaPrivate);
      assertThat(recall(app, BETA, "private-beta").body()).contains(betaPrivate);
      assertThat(recall(app, BETA, "team-beacon").body()).contains(other);
      memory.erasurePurge().runNow();
      assertThat(memory.erasureStatus("acme", "team-erasure").orElseThrow().purgeStatus().name())
          .isEqualTo("PURGED");
      members(app, team, Map.of("alpha", "MEMBER", "beta", "MEMBER"));
      var fresh = remember(app, BETA, team, "Orchidharbor ledger fresh team charter.");
      assertThat(erase(app, team, "team-erasure", SECRET).statusCode()).isEqualTo(200);
      var afterRetry = recall(app, ALPHA, team);
      assertThat(afterRetry.statusCode()).as(afterRetry.body()).isEqualTo(200);
      assertThat(afterRetry.body()).contains(fresh).doesNotContain(first, second);
    }
  }

  @Test
  void oneEpochFencesBothAgentsDuringTeamErasureBeforePhysicalDeletionFinishes() throws Exception {
    try (var app = start();
        var pool = Executors.newFixedThreadPool(3)) {
      var team = "team-race";
      members(app, team, Map.of("alpha", "MEMBER", "beta", "MEMBER"));
      var first = remember(app, ALPHA, team, "Orchidharbor Alpha old team ledger.");
      var second = remember(app, BETA, team, "Orchidharbor Beta old team ledger.");
      var begun = new CountDownLatch(1);
      var finish = new CountDownLatch(1);
      var memory = app.getBean(Memory.class);
      var erasure =
          pool.submit(
              () ->
                  memory.erase(
                      Principal.user(team, "acme"),
                      MemoryScope.of("acme", team),
                      "team-race-erasure",
                      certificate -> {
                        begun.countDown();
                        try {
                          if (!finish.await(30, TimeUnit.SECONDS))
                            throw new IllegalStateException("test gate timed out");
                        } catch (InterruptedException interrupted) {
                          Thread.currentThread().interrupt();
                          throw new IllegalStateException(interrupted);
                        }
                      }));
      var reads = new java.util.ArrayList<java.util.concurrent.Future<HttpResponse<String>>>();
      try {
        assertThat(begun.await(20, TimeUnit.SECONDS)).isTrue();
        for (var agent : List.of(ALPHA, BETA)) {
          var read = pool.submit(() -> recall(app, agent, team));
          reads.add(read);
          try {
            var response = read.get(250, TimeUnit.MILLISECONDS);
            assertThat(response.statusCode()).as(response.body()).isIn(200, 403);
            if (response.statusCode() == 200) assertThat(data(response).size()).isZero();
            assertThat(response.body()).doesNotContain(first, second);
          } catch (java.util.concurrent.TimeoutException waitingForErasure) {
            // Blocking until erasure completes is also atomic; it must never return old content.
          }
        }
      } finally {
        finish.countDown();
      }
      var certificate = erasure.get(20, TimeUnit.SECONDS);
      for (var read : reads) {
        var response = read.get(20, TimeUnit.SECONDS);
        assertThat(response.statusCode()).as(response.body()).isIn(200, 403);
        assertThat(response.body()).doesNotContain(first, second);
        if (response.statusCode() == 200) assertThat(data(response).size()).isZero();
      }
      assertThat(certificate.segmentEpoch()).isPositive();
      assertThat(memory.engine().records(MemoryScope.of("acme", team))).isEmpty();
    }
  }
}
