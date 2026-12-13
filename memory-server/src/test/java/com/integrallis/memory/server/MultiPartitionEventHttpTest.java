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

/** Real credentials, partition membership and the event preview/apply HTTP pair (#461). */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MultiPartitionEventHttpTest {
  private static final Entry DEPLOY = caller("eventDeploy1", "deploy", true);
  private static final Entry OTHER = caller("eventOther01", "other", true);
  private static final Entry NO_CAP = caller("eventNoCap01", "nocap", false);
  @TempDir static Path dir;
  private ConfigurableApplicationContext app;

  private static Entry caller(String key, String id, boolean multi) {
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
            List.of("ci"),
            "authorities",
            List.of("HOOK"),
            "capabilities",
            multi ? List.of("events:multi", "membership:admin") : List.of()));
  }

  @BeforeAll
  void start() throws Exception {
    var file = dir.resolve("principals.json");
    write(file, fields(List.of(DEPLOY, OTHER, NO_CAP)));
    app =
        boot(
            "--memory.server.auth=principals",
            "--memory.server.token=",
            "--memory.server.principals.file=" + file,
            "--memory.server.data-dir=" + dir.resolve("data"),
            "--memory.server.events.enabled=true");
  }

  @AfterAll
  void stop() {
    if (app != null) app.close();
  }

  private void members(String scope, boolean deploy) throws Exception {
    var entries =
        deploy
            ? Map.of("deploy", "MEMBER", "other", "MEMBER", "nocap", "MEMBER")
            : Map.of("other", "MEMBER", "nocap", "MEMBER");
    var response =
        send(
            app,
            "PUT",
            "/api/v1/partitions/" + scope + "/members",
            body("namespace", "acme", "kind", "SHARED", "entries", entries),
            OTHER.token());
    assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
  }

  private String claim(String scope, String subject) throws Exception {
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
                "ci",
                "authority",
                "HOOK",
                "memoryType",
                "semantic",
                "text",
                subject + " uses release seven.",
                "subject",
                subject,
                "predicate",
                "deployed-from",
                "object",
                "release seven"),
            OTHER.token());
    assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
    return data(response).path("id").asString();
  }

  private List<String> partitions(String subject) throws Exception {
    var scopes = List.of("ch-" + subject + "-a", "ch-" + subject + "-b");
    for (var scope : scopes) {
      members(scope, true);
      claim(scope, subject);
    }
    return scopes;
  }

  private HttpResponse<String> preview(Object scopes, String subject, Entry caller)
      throws Exception {
    return send(
        app,
        "POST",
        "/api/v1/events/preview",
        body(
            "namespace",
            "acme",
            "scopes",
            scopes,
            "source",
            "ci",
            "subject",
            subject,
            "predicate",
            "deployed-from",
            "reason",
            "SUPERSEDED",
            "authority",
            "HOOK"),
        caller.token());
  }

  private String previewId(Object scopes, String subject) throws Exception {
    var response = preview(scopes, subject, DEPLOY);
    assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
    assertThat(data(response).path("total").asInt()).isEqualTo(2);
    return data(response).path("previewId").asString();
  }

  private HttpResponse<String> apply(String id, Entry caller) throws Exception {
    return send(
        app,
        "POST",
        "/api/v1/events/apply",
        body("namespace", "acme", "previewId", id),
        caller.token());
  }

  private int current(String scope, String subject) throws Exception {
    var response =
        send(
            app,
            "POST",
            "/api/v1/memories/search",
            body("namespace", "acme", "scope", scope, "query", subject, "limit", 20),
            OTHER.token());
    assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
    return data(response).size();
  }

  @Test
  void previewIsNonMutatingAndOnlyItsOwnerCanApplyItOnce() throws Exception {
    var scopes = partitions("ownership");
    var id = previewId(scopes, "ownership");
    for (var scope : scopes) assertThat(current(scope, "ownership")).isEqualTo(1);
    var wrong = apply(id, OTHER);
    assertThat(wrong.statusCode()).as(wrong.body()).isEqualTo(409);
    var accepted = apply(id, DEPLOY);
    assertThat(accepted.statusCode()).as(accepted.body()).isEqualTo(200);
    assertThat(data(accepted).path("total").asInt()).isEqualTo(2);
    for (var scope : scopes) assertThat(current(scope, "ownership")).isZero();
    assertThat(apply(id, DEPLOY).statusCode()).isEqualTo(409);
  }

  @Test
  void losingMembershipInOnePartitionClosesNothing() throws Exception {
    var scopes = partitions("revocation");
    var id = previewId(scopes, "revocation");
    members(scopes.get(1), false);
    var denied = apply(id, DEPLOY);
    assertThat(denied.statusCode()).as(denied.body()).isEqualTo(403);
    for (var scope : scopes) assertThat(current(scope, "revocation")).isEqualTo(1);
  }

  @Test
  void aStalePartitionRefusesTheWholeApply() throws Exception {
    var scopes = partitions("staleevent");
    var id = previewId(scopes, "staleevent");
    claim(scopes.get(1), "unrelated");
    var stale = apply(id, DEPLOY);
    assertThat(stale.statusCode()).as(stale.body()).isEqualTo(409);
    assertThat(current(scopes.get(0), "staleevent")).isEqualTo(1);
    assertThat(current(scopes.get(1), "staleevent")).isEqualTo(2);
  }

  @Test
  void capabilityIsRequiredEvenForPreviewAndCannotBeSuppliedInTheBody() throws Exception {
    var scopes = partitions("capability");
    var denied = preview(scopes, "capability", NO_CAP);
    assertThat(denied.statusCode()).as(denied.body()).isEqualTo(403);
    var id = previewId(scopes, "capability");
    assertThat(apply(id, NO_CAP).statusCode()).isEqualTo(403);
    var forged =
        send(
            app,
            "POST",
            "/api/v1/events/apply",
            body("namespace", "acme", "previewId", id, "capabilities", List.of("events:multi")),
            NO_CAP.token());
    assertThat(forged.statusCode()).as(forged.body()).isEqualTo(400);
    for (var scope : scopes) assertThat(current(scope, "capability")).isEqualTo(1);
  }

  @Test
  void wildcardExcludesInaccessiblePartitionsAndExplicitSelectionRefusesThem() throws Exception {
    var scopes = partitions("wildcardevent");
    var forbidden = "ch-wildcardevent-private";
    members(forbidden, false);
    claim(forbidden, "wildcardevent");
    var denied = preview(List.of(scopes.get(0), forbidden), "wildcardevent", DEPLOY);
    assertThat(denied.statusCode()).as(denied.body()).isEqualTo(403);
    var response = preview("*", "wildcardevent", DEPLOY);
    assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
    assertThat(response.body()).doesNotContain(forbidden);
    assertThat(data(response).path("total").asInt()).isEqualTo(2);
    var accepted = apply(data(response).path("previewId").asString(), DEPLOY);
    assertThat(accepted.statusCode()).as(accepted.body()).isEqualTo(200);
    assertThat(current(forbidden, "wildcardevent")).isEqualTo(1);
  }

  @Test
  void malformedScopeListsAndUnknownFieldsAreRefused() throws Exception {
    for (var scopes :
        List.of(List.of(), List.of("ch-repeat", "ch-repeat"), List.of(42), "ch-single")) {
      var response = preview(scopes, "malformed", DEPLOY);
      assertThat(response.statusCode()).as(response.body()).isEqualTo(400);
    }
    var wrongType =
        send(
            app,
            "POST",
            "/api/v1/events/apply",
            body("namespace", "acme", "previewId", List.of("not-text")),
            DEPLOY.token());
    assertThat(wrongType.statusCode()).as(wrongType.body()).isEqualTo(400);
  }
}
