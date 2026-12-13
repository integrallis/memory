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

import com.integrallis.memory.server.CredentialIdentityHttpTest.Entry;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.ConfigurableApplicationContext;
import tools.jackson.databind.JsonNode;

/** Authenticated author roles govern contradictions and their review resolutions (#464). */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RolePrecedenceHttpTest {
  private static final Entry PRIYA = person("priya", List.of("vp"));
  private static final Entry RAJ = person("raj", List.of("engineer"));
  private static final Entry LEAD = person("lead", List.of("engineer", "lead"));
  private static final Entry GUEST = person("guest", List.of("visitor"));
  private static final Entry SLACK =
      entry(
          "roleSlack001",
          "slack",
          "service",
          Map.of(
              "tenants",
              List.of("acme"),
              "partitions",
              List.of("ch-*"),
              "actsFor",
              List.of("priya", "raj", "lead", "guest"),
              "capabilities",
              List.of("membership:admin"),
              "sources",
              List.of("slack"),
              "authorities",
              List.of("HUMAN")));

  private static Entry person(String id, List<String> roles) {
    return entry(
        ("role" + id + "00000000").substring(0, 12),
        id,
        "user",
        Map.of(
            "tenants",
            List.of("acme"),
            "partitions",
            List.of("ch-*"),
            "roles",
            roles,
            "authorities",
            List.of("HUMAN")));
  }

  @TempDir static Path dir;
  private ConfigurableApplicationContext enabled;
  private ConfigurableApplicationContext disabled;

  @BeforeAll
  void start() throws Exception {
    var file = dir.resolve("principals.json");
    write(file, fields(List.of(PRIYA, RAJ, LEAD, GUEST, SLACK)));
    enabled =
        boot(
            "--memory.server.auth=principals",
            "--memory.server.token=",
            "--memory.server.principals.file=" + file,
            "--memory.server.data-dir=" + dir.resolve("on"),
            "--memory.server.roles.acme.ladder=vp > lead > engineer",
            "--memory.server.trust.authoritative=rq-reviewer",
            "--memory.server.trust.credentials="
                + "b12c027a0ccc7079d611bcdb5be319280e5733208ce4504a63893887acb141cc:verifier:*:rq-reviewer",
            "--memory.server.review.enabled=false");
    disabled =
        boot(
            "--memory.server.auth=principals",
            "--memory.server.token=",
            "--memory.server.principals.file=" + file,
            "--memory.server.data-dir=" + dir.resolve("off"),
            "--memory.server.review.enabled=false");
  }

  @AfterAll
  void stop() {
    if (enabled != null) enabled.close();
    if (disabled != null) disabled.close();
  }

  private void channel(ConfigurableApplicationContext app, String channel) throws Exception {
    var response =
        send(
            app,
            "PUT",
            "/api/v1/partitions/" + channel + "/members",
            body(
                "namespace",
                "acme",
                "kind",
                "SHARED",
                "entries",
                Map.of(
                    "priya", "MEMBER", "raj", "MEMBER", "lead", "MEMBER", "guest", "MEMBER",
                    "slack", "MEMBER")),
            SLACK.token());
    assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
  }

  private JsonNode claim(
      ConfigurableApplicationContext app, String channel, String author, String object, int day)
      throws Exception {
    var response =
        send(
            app,
            "POST",
            "/api/v1/memories",
            body(
                "scope",
                channel,
                "namespace",
                "acme",
                "actingFor",
                author,
                "authority",
                "HUMAN",
                "source",
                "slack",
                "memoryType",
                "semantic",
                "text",
                "Atlas uses " + object + ".",
                "subject",
                "atlas",
                "predicate",
                "database",
                "object",
                object,
                "validFrom",
                "2026-11-0" + day + "T09:00:00Z"),
            SLACK.token());
    assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
    return data(response);
  }

  private JsonNode reviews(ConfigurableApplicationContext app, String channel) throws Exception {
    var response =
        send(
            app, "GET", "/api/v1/review?scope=" + channel + "&namespace=acme", null, SLACK.token());
    assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
    return data(response);
  }

  private JsonNode record(ConfigurableApplicationContext app, String channel, String id)
      throws Exception {
    var response =
        send(
            app,
            "GET",
            "/api/v1/memories/semantic/" + id + "?scope=" + channel + "&namespace=acme",
            null,
            SLACK.token());
    assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
    return data(response);
  }

  private HttpResponse<String> resolve(String channel, String item, String action, Entry resolver)
      throws Exception {
    return send(
        enabled,
        "POST",
        "/api/v1/review/" + item + "/resolve",
        body("scope", channel, "namespace", "acme", "action", action, "authority", "HUMAN"),
        resolver.token());
  }

  @Test
  void lowerRoleWaitsForReviewEvenWhenTheOrdinaryQueueIsOffAndCannotAcceptItself()
      throws Exception {
    var channel = "ch-resolution";
    channel(enabled, channel);
    var original = claim(enabled, channel, "priya", "Postgres", 1).path("id").asString();
    var lower = claim(enabled, channel, "raj", "MySQL", 2);
    assertThat(lower.path("metadata").has("supersedes")).isFalse();
    assertThat(record(enabled, channel, original).path("validTo").isNull()).isTrue();
    var items = reviews(enabled, channel);
    assertThat(items.size()).isEqualTo(1);
    var item = items.get(0).path("id").asString();
    assertThat(items.get(0).path("kind").asString()).isEqualTo("CONFLICT");
    for (var resolver : List.of(RAJ, LEAD, GUEST)) {
      var refused = resolve(channel, item, "ACCEPT_CANDIDATE", resolver);
      assertThat(refused.statusCode()).as(refused.body()).isEqualTo(403);
      assertThat(reviews(enabled, channel).size()).isEqualTo(1);
      assertThat(record(enabled, channel, original).path("validTo").isNull()).isTrue();
    }
    var accepted = resolve(channel, item, "ACCEPT_CANDIDATE", PRIYA);
    assertThat(accepted.statusCode()).as(accepted.body()).isEqualTo(200);
    assertThat(record(enabled, channel, original).path("validTo").isTextual()).isTrue();
    assertThat(reviews(enabled, channel).size()).isZero();
  }

  @Test
  void repeatedLowerRoleWritesCannotUseTheirOwnPendingClaimToBypassTheOwner() throws Exception {
    var channel = "ch-repeat";
    channel(enabled, channel);
    var original = claim(enabled, channel, "priya", "Postgres", 1).path("id").asString();
    claim(enabled, channel, "raj", "MySQL", 2);
    var repeated = claim(enabled, channel, "raj", "SQLite", 3);
    assertThat(repeated.path("metadata").has("supersedes")).isFalse();
    assertThat(reviews(enabled, channel).size()).isEqualTo(2);
    assertThat(record(enabled, channel, original).path("validTo").isNull()).isTrue();
  }

  @Test
  void aLowerRankMayKeepOrDismissTheCandidate() throws Exception {
    for (var action : List.of("KEEP_INCUMBENT", "DISMISS")) {
      var channel = "ch-" + action.toLowerCase(java.util.Locale.ROOT);
      channel(enabled, channel);
      var original = claim(enabled, channel, "priya", "Postgres", 1).path("id").asString();
      claim(enabled, channel, "raj", "MySQL", 2);
      var item = reviews(enabled, channel).get(0).path("id").asString();
      var response = resolve(channel, item, action, RAJ);
      assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
      assertThat(record(enabled, channel, original).path("validTo").isNull()).isTrue();
    }
  }

  @Test
  void higherEqualUnrankedAndDisabledComparisonsKeepExistingSupersession() throws Exception {
    for (var pair :
        List.of(
            List.of("raj", "lead"),
            List.of("priya", "priya"),
            List.of("guest", "raj"),
            List.of("priya", "guest"),
            List.of("priya", "raj"))) {
      var app = pair.equals(List.of("priya", "raj")) ? disabled : enabled;
      var channel = "ch-" + pair.get(0) + "-" + pair.get(1);
      channel(app, channel);
      var original = claim(app, channel, pair.get(0), "Postgres", 1).path("id").asString();
      var replacement = claim(app, channel, pair.get(1), "MySQL", 2);
      assertThat(replacement.path("metadata").path("supersedes").asString()).isEqualTo(original);
      assertThat(record(app, channel, original).path("validTo").isTextual()).isTrue();
      assertThat(reviews(app, channel).size()).isZero();
    }
  }

  @Test
  void aTrustReviewerCredentialDoesNotEraseTheAuthenticatedResolversRole() throws Exception {
    var channel = "ch-trust-reviewer";
    channel(enabled, channel);
    claim(enabled, channel, "priya", "Postgres", 1);
    claim(enabled, channel, "raj", "MySQL", 2);
    var item = reviews(enabled, channel).get(0).path("id").asString();
    var port =
        ((org.springframework.boot.web.server.context.WebServerApplicationContext) enabled)
            .getWebServer()
            .getPort();
    var json = tools.jackson.databind.json.JsonMapper.builder().build();
    try (var http = java.net.http.HttpClient.newHttpClient()) {
      for (var resolver : List.of(RAJ, PRIYA)) {
        var request =
            java.net.http.HttpRequest.newBuilder(
                    java.net.URI.create(
                        "http://127.0.0.1:" + port + "/api/v1/review/" + item + "/resolve"))
                .timeout(java.time.Duration.ofSeconds(30))
                .header("Authorization", "Bearer " + resolver.token())
                .header("X-Trust-Credential", "rq-reviewer-secret")
                .header("Content-Type", "application/json")
                .POST(
                    java.net.http.HttpRequest.BodyPublishers.ofString(
                        json.writeValueAsString(
                            body(
                                "scope",
                                channel,
                                "namespace",
                                "acme",
                                "action",
                                "ACCEPT_CANDIDATE",
                                "authority",
                                "HUMAN"))))
                .build();
        var response = http.send(request, java.net.http.HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode())
            .as(response.body())
            .isEqualTo(resolver == RAJ ? 403 : 200);
        if (resolver == PRIYA) {
          assertThat(data(response).path("resolution").path("by").asString()).isEqualTo("priya");
        }
      }
    }
  }
}
