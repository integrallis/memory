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

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.server.CredentialIdentityHttpTest.Entry;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.ConfigurableApplicationContext;

/** One search across named partitions, with real credential and membership enforcement (#476). */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MultiScopeRecallHttpTest {
  private static final Entry WRITER = caller("recallWrite1", "writer", true);
  private static final Entry READER = caller("recallRead01", "reader", false);
  @TempDir static Path dir;
  private ConfigurableApplicationContext app;

  private static Entry caller(String key, String id, boolean admin) {
    return entry(
        key,
        id,
        "service",
        Map.of(
            "tenants",
            List.of("acme"),
            "partitions",
            List.of("ch-*"),
            "sources",
            List.of("slack"),
            "authorities",
            List.of("HUMAN"),
            "capabilities",
            admin ? List.of("membership:admin") : List.of()));
  }

  @BeforeAll
  void start() throws Exception {
    var file = dir.resolve("principals.json");
    write(file, fields(List.of(WRITER, READER)));
    app =
        boot(
            "--memory.server.auth=principals",
            "--memory.server.token=",
            "--memory.server.principals.file=" + file,
            "--memory.server.retrieval.graph-hops=2",
            "--memory.server.data-dir=" + dir.resolve("data"));
  }

  @AfterAll
  void stop() {
    if (app != null) app.close();
  }

  private void members(String scope, boolean readable) throws Exception {
    var entries =
        readable ? Map.of("writer", "MEMBER", "reader", "READER") : Map.of("writer", "MEMBER");
    var response =
        send(
            app,
            "PUT",
            "/api/v1/partitions/" + scope + "/members",
            body("namespace", "acme", "kind", "SHARED", "entries", entries),
            WRITER.token());
    assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
  }

  private String remember(String scope, String text) throws Exception {
    var response =
        send(
            app,
            "POST",
            "/api/v1/memories",
            body(
                "scope",
                scope,
                "namespace",
                "acme",
                "source",
                "slack",
                "authority",
                "HUMAN",
                "memoryType",
                "semantic",
                "text",
                text),
            WRITER.token());
    assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
    return data(response).path("id").asString();
  }

  private Map<String, Object> search(List<String> scopes, int limit) {
    return body(
        "scope",
        scopes.getFirst(),
        "namespace",
        "acme",
        "scopes",
        scopes,
        "query",
        "ledger cutover",
        "limit",
        limit,
        "touch",
        false);
  }

  @Test
  void aWalkReachesASelectedPartitionsClaimWithItsOwnScopeAndCitation() throws Exception {
    var a = "ch-walk-personal";
    var b = "ch-walk-team";
    var excluded = "ch-walk-unselected";
    for (String scope : List.of(a, b, excluded)) members(scope, true);
    var memory = app.getBean(Memory.class);
    var embedder = app.getBean(Embedder.class);
    var now = Instant.parse("2026-01-01T00:00:00Z");
    for (var row :
        List.of(
            List.of(a, "alpha", "bravo"),
            List.of(b, "bravo", "charlie"),
            List.of(excluded, "bravo", "secret"))) {
      var text = row.get(1) + " connects " + row.get(2);
      memory
          .engine()
          .remember(
              MemoryRecord.create(
                  "same",
                  MemoryScope.of("acme", row.get(0)),
                  "semantic",
                  text,
                  Map.of("subject", row.get(1), "predicate", "connects", "object", row.get(2)),
                  now),
              embedder.embed(text));
    }
    var response =
        send(
            app,
            "POST",
            "/api/v1/memories/search",
            body(
                "scope",
                a,
                "namespace",
                "acme",
                "scopes",
                List.of(a, b),
                "query",
                "alpha",
                "limit",
                1,
                "touch",
                false),
            READER.token());
    assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
    assertThat(data(response)).hasSize(1);
    assertThat(data(response).get(0).path("scope").asString()).isEqualTo(b);
    assertThat(data(response).get(0).path("id").asString()).startsWith("walk:");
    assertThat(response.body()).contains("charlie").doesNotContain("secret");

    members(b, false);
    var refused =
        send(
            app,
            "POST",
            "/api/v1/memories/search",
            body(
                "scope",
                a,
                "namespace",
                "acme",
                "scopes",
                List.of(a, b),
                "query",
                "alpha",
                "limit",
                1),
            READER.token());
    assertThat(refused.statusCode()).isEqualTo(403);
    assertThat(refused.body()).doesNotContain("charlie", "secret");
  }

  @Test
  void credentialedReaderCannotMultiplyAGrantBySelectingMorePartitions() throws Exception {
    var agent =
        entry(
            "cappedRead01",
            "cap-reader",
            "agent",
            Map.of("tenants", List.of("acme"), "partitions", List.of("ch-*")));
    var file = dir.resolve("capped-principals.json");
    write(file, fields(List.of(WRITER, agent)));
    try (var capped =
        boot(
            "--memory.server.auth=principals",
            "--memory.server.token=",
            "--memory.server.principals.file=" + file,
            "--memory.server.isolation.agent-private=true",
            "--memory.server.isolation.grants=cap-reader>planner:1",
            "--memory.server.retrieval.graph-hops=2",
            "--memory.server.retrieval.narrate-expansion=false",
            "--memory.server.data-dir=" + dir.resolve("capped-data"))) {
      var memory = capped.getBean(Memory.class);
      var embedder = capped.getBean(Embedder.class);
      var scopes = List.of("ch-cap-primary", "ch-cap-team");
      for (int i = 0; i < scopes.size(); i++) {
        var scope = scopes.get(i);
        var membership =
            send(
                capped,
                "PUT",
                "/api/v1/partitions/" + scope + "/members",
                body(
                    "namespace",
                    "acme",
                    "kind",
                    "SHARED",
                    "entries",
                    Map.of("writer", "MEMBER", "cap-reader", "READER")),
                WRITER.token());
        assertThat(membership.statusCode()).as(membership.body()).isEqualTo(200);
        var subject = i == 0 ? "alpha" : "bravo";
        var object = i == 0 ? "bravo" : "charlie";
        var text = subject + " connects " + object;
        memory
            .engine()
            .remember(
                MemoryRecord.create(
                    "borrowed-" + i,
                    MemoryScope.of("acme", scope).withAgent("planner"),
                    "semantic",
                    text,
                    Map.of("subject", subject, "predicate", "connects", "object", object),
                    Instant.now()),
                embedder.embed(text));
      }
      for (int limit : new int[] {1, 2}) {
        var response =
            send(
                capped,
                "POST",
                "/api/v1/memories/search",
                body(
                    "scope",
                    scopes.getFirst(),
                    "scopes",
                    scopes,
                    "namespace",
                    "acme",
                    "query",
                    "alpha",
                    "limit",
                    limit,
                    "touch",
                    false),
                agent.token());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(data(response)).as(response.body()).hasSize(1);
        assertThat(data(response).get(0).path("id").asString()).isEqualTo("borrowed-0");
        assertThat(response.body()).doesNotContain("charlie", "borrowed-1");
      }
    }
  }

  @Test
  void oneRecallBackfillsOnlyExplicitReadablePartitions() throws Exception {
    var a = "ch-recall-primary";
    var b = "ch-recall-engineering";
    var c = "ch-recall-unrequested";
    for (var scope : List.of(a, b, c)) members(scope, true);
    var first = remember(a, "The Atlas kickoff is in the big meeting room.");
    var second = remember(b, "Engineering decided the ledger cutover happens on a weekend.");
    var excluded = remember(c, "Beacon uses a weekday for its map tile cutover.");
    var response =
        send(app, "POST", "/api/v1/memories/search", search(List.of(a, b), 5), READER.token());
    assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
    var ids = new ArrayList<String>();
    data(response).forEach(record -> ids.add(record.path("id").asString()));
    assertThat(ids).containsExactly(first, second).doesNotContain(excluded);
    assertThat(data(response).get(1).path("scope").asString()).isEqualTo(b);
    var limited =
        send(app, "POST", "/api/v1/memories/search", search(List.of(a, b), 1), READER.token());
    assertThat(limited.statusCode()).as(limited.body()).isEqualTo(200);
    assertThat(data(limited).size()).isEqualTo(1);
    assertThat(data(limited).get(0).path("id").asString()).isEqualTo(first);
  }

  @Test
  void deniedSupplementaryPartitionRefusesEvenWhenPrimaryWouldFillThePage() throws Exception {
    var a = "ch-recall-denied-primary";
    var b = "ch-recall-denied-secondary";
    members(a, true);
    members(b, false);
    var id = remember(a, "The primary ledger uses Thursday as its cutover date.");
    remember(b, "A confidential secondary ledger uses Friday.");
    var memory = app.getBean(Memory.class);
    var scope = MemoryScope.of("acme", a);
    var before = memory.engine().get(scope, id).orElseThrow();
    var request = search(List.of(a, b), 1);
    request.put("touch", true);
    var response = send(app, "POST", "/api/v1/memories/search", request, READER.token());
    assertThat(response.statusCode()).as(response.body()).isEqualTo(403);
    assertThat(response.body()).doesNotContain("confidential secondary ledger");
    assertThat(memory.engine().get(scope, id).orElseThrow()).isEqualTo(before);
  }

  @Test
  void membershipIsCheckedAgainOnEverySearch() throws Exception {
    var a = "ch-recall-live-primary";
    var b = "ch-recall-live-secondary";
    members(a, true);
    members(b, true);
    remember(a, "The primary ledger has a documented cutover.");
    remember(b, "The engineering ledger has a weekend cutover.");
    var request = search(List.of(a, b), 5);
    assertThat(send(app, "POST", "/api/v1/memories/search", request, READER.token()).statusCode())
        .isEqualTo(200);
    members(b, false);
    assertThat(send(app, "POST", "/api/v1/memories/search", request, READER.token()).statusCode())
        .isEqualTo(403);
  }

  @Test
  void anErasureDuringRecallCannotRelabelOldResultsWithTheNewEpoch() throws Exception {
    erasureDuringRecall("/search", true);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(
      strings = {"/search", "/search/explain", "/context"})
  void singlePartitionReadsAlsoKeepTheirPreReadEpoch(String route) throws Exception {
    erasureDuringRecall(route, false);
  }

  private void erasureDuringRecall(String route, boolean multi) throws Exception {
    var suffix = route.replace('/', '-') + "-" + multi;
    var a = "ch-recall-epoch-primary" + suffix;
    var b = "ch-recall-epoch-secondary" + suffix;
    members(a, true);
    members(b, true);
    remember(a, "The primary ledger has its own cutover.");
    remember(b, "The secondary ledger was read before erasure.");
    var memory = app.getBean(Memory.class);
    var scope = MemoryScope.of("acme", multi ? b : a);
    var before = memory.engine().erasureEpoch(scope);
    var previous = memory.secured().validator().orElse(null);
    var erased = new java.util.concurrent.atomic.AtomicBoolean();
    memory
        .secured()
        .validator(
            new com.integrallis.memory.api.provenance.Validator() {
              public String id() {
                return "recall-epoch-fixture";
              }

              public com.integrallis.memory.api.provenance.Validation validate(
                  com.integrallis.memory.api.model.MemoryRecord record, java.time.Instant now) {
                if (record.scope().sameSegment(scope) && erased.compareAndSet(false, true)) {
                  memory.engine().erase(scope, "recall-epoch-erasure" + suffix, now, "test", true);
                }
                return new com.integrallis.memory.api.provenance.Validation(
                    com.integrallis.memory.api.provenance.Validation.Outcome.CONFIRMED, "fixture");
              }
            });
    try {
      var request = search(List.of(a, b), 5);
      if (!multi) request.remove("scopes");
      var response = send(app, "POST", "/api/v1/memories" + route, request, READER.token());
      assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
      assertThat(erased).isTrue();
      assertThat(memory.engine().erasureEpoch(scope)).isGreaterThan(before);
      long returnedEpoch;
      if (multi) {
        var epochs =
            tools.jackson.databind.json.JsonMapper.builder()
                .build()
                .readTree(response.headers().firstValue("Memory-Erasure-Epochs").orElseThrow());
        returnedEpoch = epochs.path(b).asLong();
      } else {
        returnedEpoch =
            Long.parseLong(response.headers().firstValue("Memory-Erasure-Epoch").orElseThrow());
      }
      assertThat(returnedEpoch).isEqualTo(before);
      var port =
          ((org.springframework.boot.web.server.context.WebServerApplicationContext) app)
              .getWebServer()
              .getPort();
      var derived =
          body(
              "scope",
              scope.scopeId(),
              "namespace",
              "acme",
              "source",
              "slack",
              "authority",
              "HUMAN",
              "memoryType",
              "semantic",
              "text",
              "Derived from the erased ledger.");
      var write =
          java.net.http.HttpRequest.newBuilder(
                  java.net.URI.create("http://127.0.0.1:" + port + "/api/v1/memories"))
              .timeout(java.time.Duration.ofSeconds(60))
              .header("Authorization", "Bearer " + WRITER.token())
              .header("Content-Type", "application/json")
              .header("If-Erasure-Epoch", Long.toString(returnedEpoch))
              .POST(
                  java.net.http.HttpRequest.BodyPublishers.ofString(
                      tools.jackson.databind.json.JsonMapper.builder()
                          .build()
                          .writeValueAsString(derived)))
              .build();
      try (var client = java.net.http.HttpClient.newHttpClient()) {
        var refused = client.send(write, java.net.http.HttpResponse.BodyHandlers.ofString());
        assertThat(refused.statusCode()).as(refused.body()).isEqualTo(409);
      }
      assertThat(memory.engine().records(scope)).isEmpty();
    } finally {
      memory.secured().validator(previous);
    }
  }

  @Test
  void rejectsAmbiguousUnboundedOrUnsupportedRequests() throws Exception {
    var a = "ch-recall-validation";
    members(a, true);
    for (var scopes :
        List.of(List.<String>of(), List.of(a, a), List.of("ch-other", a), List.of(a, "*"))) {
      var request = search(List.of(a), 5);
      request.put("scopes", scopes);
      assertThat(send(app, "POST", "/api/v1/memories/search", request, READER.token()).statusCode())
          .as(scopes.toString())
          .isEqualTo(400);
    }
    var tooMany = new ArrayList<String>();
    tooMany.add(a);
    for (var i = 0; i < 64; i++) tooMany.add("ch-over-limit-" + i);
    assertThat(
            send(app, "POST", "/api/v1/memories/search", search(tooMany, 5), READER.token())
                .statusCode())
        .isEqualTo(400);
    var tooLarge = search(List.of(a), 1001);
    assertThat(send(app, "POST", "/api/v1/memories/search", tooLarge, READER.token()).statusCode())
        .isEqualTo(400);
    var overflow = search(List.of(a), Integer.MAX_VALUE);
    overflow.put("offset", Integer.MAX_VALUE);
    assertThat(send(app, "POST", "/api/v1/memories/search", overflow, READER.token()).statusCode())
        .isEqualTo(400);
    var explained = search(List.of(a), 5);
    explained.put("explain", true);
    assertThat(send(app, "POST", "/api/v1/memories/search", explained, READER.token()).statusCode())
        .isEqualTo(400);
    for (var route : List.of("/api/v1/memories/search/explain", "/api/v1/memories/context")) {
      assertThat(send(app, "POST", route, search(List.of(a), 5), READER.token()).statusCode())
          .as(route)
          .isEqualTo(400);
    }
  }

  @Test
  void paginationKeepsCurrentVersionsWithTheirOwnPartitionAndReportsEachEpoch() throws Exception {
    var a = "ch-recall-history-a";
    var b = "ch-recall-history-b";
    members(a, true);
    members(b, true);
    var memory = app.getBean(Memory.class);
    var previous = memory.engine().appendCurrentVersion();
    memory.engine().appendCurrentVersion(true);
    try {
      for (var name : List.of(a, b)) {
        var scope = MemoryScope.of("acme", name);
        var first = java.time.Instant.parse("2026-01-01T00:00:00Z");
        var next = java.time.Instant.parse("2026-02-01T00:00:00Z");
        var old =
            com.integrallis.memory.api.model.MemoryRecord.create(
                "old",
                scope,
                com.integrallis.memory.api.model.MemoryType.SEMANTIC,
                "The ledger used Thursday.",
                Map.of(),
                first);
        var updated =
            com.integrallis.memory.api.model.MemoryRecord.create(
                "new",
                scope,
                com.integrallis.memory.api.model.MemoryType.SEMANTIC,
                "The ledger now uses Friday.",
                Map.of(),
                next);
        var embedder = app.getBean(com.integrallis.memory.api.inference.Embedder.class);
        memory.engine().remember(old, embedder.embed(old.content()));
        memory
            .engine()
            .supersede(
                scope,
                "old",
                null,
                updated,
                embedder.embed(updated.content()),
                com.integrallis.memory.api.admission.AdmissionSettings.defaults(),
                com.integrallis.memory.api.admission.MemoryGovernor.none(),
                next,
                "writer",
                com.integrallis.memory.core.MemoryStore.CandidateAccess.system("test"));
      }
      var request = search(List.of(a, b), 1);
      request.put("offset", 1);
      request.put("validAt", "2026-01-15T00:00:00Z");
      var response = send(app, "POST", "/api/v1/memories/search", request, READER.token());
      assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
      assertThat(data(response).size()).isEqualTo(2);
      assertThat(data(response).get(0).path("id").asString()).isEqualTo("old");
      assertThat(data(response).get(1).path("id").asString()).isEqualTo("new");
      data(response).forEach(record -> assertThat(record.path("scope").asString()).isEqualTo(b));
      var epochs =
          tools.jackson.databind.json.JsonMapper.builder()
              .build()
              .readTree(response.headers().firstValue("Memory-Erasure-Epochs").orElseThrow());
      assertThat(epochs.size()).isEqualTo(2);
      assertThat(epochs.has(a)).isTrue();
      assertThat(epochs.has(b)).isTrue();
      assertThat(epochs.path(b).asLong())
          .isEqualTo(memory.engine().erasureEpoch(MemoryScope.of("acme", b)));
      assertThat(response.headers().firstValue("Memory-Erasure-Epoch"))
          .contains(Long.toString(epochs.path(a).asLong()));
    } finally {
      memory.engine().appendCurrentVersion(previous);
    }
  }
}
