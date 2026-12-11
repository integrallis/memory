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
import static com.integrallis.memory.server.ScopeAndActingForHttpTest.remember;
import static com.integrallis.memory.server.ScopeAndActingForHttpTest.send;
import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.server.CredentialIdentityHttpTest.Entry;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.ConfigurableApplicationContext;
import tools.jackson.databind.JsonNode;

/**
 * Author stamping and forget by author over REST, slice S4 of #460
 * (docs/proposals/credential-identity.md sections 7.1, 7.4 and 11), over a real socket against the
 * server booted as it is packaged, once with per-principal credentials and once with the bootstrap
 * token.
 *
 * <p>Every write records who it is attributed to ({@code author}, {@code authorType}, {@code
 * authorRoles}) and, when that is not who made it, the {@code writer}; under asserted identity it
 * says so ({@code authorAsserted}). A request cannot state any of them. A forget preview selects by
 * author, and its apply retires only that author's records.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AuthorStampingHttpTest {

  private static final String TOKEN = "s4-bootstrap-token-0123456789abcdefghijklmnopqrstuvwxyz";

  static final Entry ALICE =
      entry(
          "s4Alice00001",
          "alice",
          "user",
          Map.of(
              "tenants", List.of("acme"), "authorities", List.of("HUMAN"), "roles", List.of("vp")));

  /** Tom holds a credential of his own; the connector's writes for him carry his roles. */
  static final Entry TOM =
      entry(
          "s4Tom0000001",
          "tom",
          "user",
          Map.of(
              "tenants",
              List.of("acme"),
              "authorities",
              List.of("HUMAN"),
              "roles",
              List.of("lead", "engineer")));

  static final Entry SLACK =
      entry(
          "s4Slack00001",
          "slack-connector",
          "service",
          Map.of(
              "tenants",
              List.of("acme"),
              "partitions",
              List.of("ch-*"),
              "actsFor",
              List.of("tom", "priya", "revoked-author"),
              "agents",
              List.of("helper"),
              "capabilities",
              List.of("membership:admin"),
              "sources",
              List.of("slack"),
              "authorities",
              List.of("HUMAN"),
              "roles",
              List.of("bot")));

  /** An offboarding service: forgets by author in every channel it is a member of (#460). */
  static final Entry OFFBOARDING =
      entry(
          "s4Offboard01",
          "offboarding",
          "service",
          Map.of(
              "tenants",
              List.of("acme"),
              "partitions",
              List.of("ch-*"),
              "capabilities",
              List.of("forget:author"),
              "authorities",
              List.of("HUMAN")));

  @TempDir static Path temp;

  private ConfigurableApplicationContext principals;
  private ConfigurableApplicationContext token;

  @BeforeAll
  void start() throws Exception {
    var file = temp.resolve("principals.json");
    write(file, fields(List.of(ALICE, TOM, SLACK, OFFBOARDING)));
    principals =
        boot(
            "--memory.server.token=",
            "--memory.server.auth=principals",
            "--memory.server.principals.file=" + file,
            "--memory.server.data-dir=" + temp.resolve("principals-data"));
    token =
        boot(
            "--memory.server.token=" + TOKEN,
            "--memory.server.data-dir=" + temp.resolve("token-data"));
    var members =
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
    assertThat(members.statusCode()).as(members.body()).isEqualTo(200);
    // Channels for the forget across partitions: the offboarding service is a member of
    // #offsite-a and #offsite-b, not of #secret.
    for (var channel : List.of("ch-offsite-a", "ch-offsite-b", "ch-secret")) {
      var entries = new java.util.LinkedHashMap<String, Object>();
      entries.put("tom", "MEMBER");
      entries.put("priya", "MEMBER");
      entries.put("slack-connector", "MEMBER");
      if (!channel.equals("ch-secret")) {
        entries.put("offboarding", "MEMBER");
      }
      var acl =
          send(
              principals,
              "PUT",
              "/api/v1/partitions/" + channel + "/members",
              body("kind", "SHARED", "entries", entries),
              SLACK.token());
      assertThat(acl.statusCode()).as(acl.body()).isEqualTo(200);
    }
  }

  private String said(String channel, String who, String text) throws Exception {
    var answer =
        send(
            principals,
            "POST",
            "/api/v1/memories",
            remember(text, "scope", channel, "actingFor", who, "source", "slack"),
            SLACK.token());
    assertThat(answer.statusCode()).as(answer.body()).isEqualTo(201);
    return data(answer).path("id").asString();
  }

  /** Whether {@code id} is believed now in {@code channel}, read as the connector. */
  private boolean current(String channel, String id) throws Exception {
    var record =
        send(principals, "GET", "/api/v1/records/" + id + "?scope=" + channel, null, SLACK.token());
    assertThat(record.statusCode()).as(record.body()).isEqualTo(200);
    return data(record).path("validTo").isNull();
  }

  @Test
  void forgetByAuthorAcrossPartitionsIsOnePreviewOverEveryPartitionTheCredentialReaches()
      throws Exception {
    var tomA = said("ch-offsite-a", "tom", "Tom will miss the offsite for a hospital visit.");
    var priyaA = said("ch-offsite-a", "priya", "Priya books the offsite bus.");
    var tomB = said("ch-offsite-b", "tom", "Tom's daughter starts school on Monday.");
    var tomSecret = said("ch-secret", "tom", "Tom is interviewing elsewhere.");

    var withoutCapability =
        send(
            principals,
            "POST",
            "/api/v1/memories/forget/preview",
            body("scopes", "*", "author", "tom"),
            SLACK.token());
    assertThat(withoutCapability.statusCode())
        .as("forget:author is required: " + withoutCapability.body())
        .isEqualTo(403);
    var withoutAuthor =
        send(
            principals,
            "POST",
            "/api/v1/memories/forget/preview",
            body("scopes", "*", "type", "semantic"),
            OFFBOARDING.token());
    assertThat(withoutAuthor.statusCode()).as(withoutAuthor.body()).isEqualTo(400);

    var preview =
        send(
            principals,
            "POST",
            "/api/v1/memories/forget/preview",
            body("scopes", "*", "author", "tom"),
            OFFBOARDING.token());
    assertThat(preview.statusCode()).as(preview.body()).isEqualTo(200);
    var partitions = new java.util.TreeMap<String, List<String>>();
    for (var partition : data(preview).path("partitions")) {
      var ids = new ArrayList<String>();
      partition.path("ids").forEach(id -> ids.add(id.asString()));
      partitions.put(partition.path("scope").path("scopeId").asString(), ids);
    }
    assertThat(partitions)
        .as("the channels the service is a member of, never #secret: " + preview.body())
        .containsOnlyKeys("ch-offsite-a", "ch-offsite-b");
    assertThat(partitions.get("ch-offsite-a")).containsExactly(tomA);
    assertThat(partitions.get("ch-offsite-b")).containsExactly(tomB);
    assertThat(data(preview).path("total").asInt()).isEqualTo(2);
    assertThat(preview.body()).doesNotContain(tomSecret).doesNotContain("ch-secret");

    var apply =
        send(
            principals,
            "POST",
            "/api/v1/memories/forget/apply",
            body(
                "scopes",
                "*",
                "previewId",
                data(preview).path("previewId").asString(),
                "authority",
                "HUMAN"),
            OFFBOARDING.token());
    assertThat(apply.statusCode()).as(apply.body()).isEqualTo(200);
    assertThat(data(apply).path("applied").asInt()).isEqualTo(2);
    assertThat(current("ch-offsite-a", tomA)).isFalse();
    assertThat(current("ch-offsite-b", tomB)).isFalse();
    assertThat(current("ch-offsite-a", priyaA)).as("another author's record stays").isTrue();
    assertThat(current("ch-secret", tomSecret)).as("a partition it does not reach").isTrue();

    var again =
        send(
            principals,
            "POST",
            "/api/v1/memories/forget/apply",
            body(
                "scopes",
                "*",
                "previewId",
                data(preview).path("previewId").asString(),
                "authority",
                "HUMAN"),
            OFFBOARDING.token());
    assertThat(again.statusCode()).as("a dry run is spent by its apply").isEqualTo(409);
  }

  @Test
  void aCompositeApplyReportsEachPartitionAndRetiresNothingWhereThePartitionMoved()
      throws Exception {
    var first = said("ch-offsite-a", "priya", "Priya is out on Friday for a dentist visit.");
    var second = said("ch-offsite-b", "priya", "Priya leaves early on Tuesdays.");
    var preview =
        send(
            principals,
            "POST",
            "/api/v1/memories/forget/preview",
            body("scopes", "*", "author", "priya"),
            OFFBOARDING.token());
    assertThat(preview.statusCode()).as(preview.body()).isEqualTo(200);
    // #offsite-b moves after the dry run: its apply is refused there, the other still applies.
    said("ch-offsite-b", "tom", "Tom moved the offsite bus to nine.");
    var apply =
        send(
            principals,
            "POST",
            "/api/v1/memories/forget/apply",
            body(
                "scopes",
                "*",
                "previewId",
                data(preview).path("previewId").asString(),
                "authority",
                "HUMAN"),
            OFFBOARDING.token());
    assertThat(apply.statusCode()).as(apply.body()).isEqualTo(409);
    var outcomes = new java.util.TreeMap<String, String>();
    for (var partition : data(apply).path("partitions")) {
      outcomes.put(partition.path("scope").asString(), partition.path("outcome").asString());
    }
    assertThat(outcomes)
        .as(apply.body())
        .containsExactlyInAnyOrderEntriesOf(
            Map.of("ch-offsite-a", "applied", "ch-offsite-b", "refused"));
    assertThat(data(apply).path("applied").asInt()).isEqualTo(1);
    assertThat(data(apply).path("refused").asInt()).isEqualTo(1);
    assertThat(current("ch-offsite-b", second)).as("nothing retired where it moved").isTrue();
    assertThat(current("ch-offsite-a", first)).as("applied where it did not").isFalse();
  }

  @Test
  void aCompositeApplyRechecksMembershipAfterItsPreview() throws Exception {
    var channel = "ch-revoked";
    var members =
        send(
            principals,
            "PUT",
            "/api/v1/partitions/" + channel + "/members",
            body(
                "kind",
                "SHARED",
                "entries",
                Map.of(
                    "slack-connector",
                    "MEMBER",
                    "offboarding",
                    "MEMBER",
                    "revoked-author",
                    "MEMBER")),
            SLACK.token());
    assertThat(members.statusCode()).as(members.body()).isEqualTo(200);
    var id = said(channel, "revoked-author", "The retreat is scheduled for next month.");
    var preview =
        send(
            principals,
            "POST",
            "/api/v1/memories/forget/preview",
            body("scopes", "*", "author", "revoked-author"),
            OFFBOARDING.token());
    assertThat(preview.statusCode()).as(preview.body()).isEqualTo(200);
    assertThat(data(preview).path("total").asInt()).isEqualTo(1);
    var revoked =
        send(
            principals,
            "PUT",
            "/api/v1/partitions/" + channel + "/members",
            body(
                "kind",
                "SHARED",
                "entries",
                Map.of("slack-connector", "MEMBER", "revoked-author", "MEMBER")),
            SLACK.token());
    assertThat(revoked.statusCode()).as(revoked.body()).isEqualTo(200);
    var apply =
        send(
            principals,
            "POST",
            "/api/v1/memories/forget/apply",
            body(
                "scopes",
                "*",
                "previewId",
                data(preview).path("previewId").asString(),
                "authority",
                "HUMAN"),
            OFFBOARDING.token());
    assertThat(apply.statusCode()).as(apply.body()).isEqualTo(409);
    assertThat(data(apply).path("applied").asInt()).isZero();
    assertThat(data(apply).path("refused").asInt()).isEqualTo(1);
    assertThat(current(channel, id)).isTrue();
  }

  @AfterAll
  void stop() {
    for (var app : new ConfigurableApplicationContext[] {principals, token}) {
      if (app != null) {
        app.close();
      }
    }
  }

  private static JsonNode metadata(JsonNode record) {
    return record.path("metadata");
  }

  @Test
  void aConnectorWritingActingForAUserRecordsTheConnectorAsWriterAndTheUserAsAuthor()
      throws Exception {
    var answer =
        send(
            principals,
            "POST",
            "/api/v1/memories",
            remember(
                "The demo moved to Friday.",
                "scope",
                "ch-general",
                "actingFor",
                "tom",
                "source",
                "slack"),
            SLACK.token());
    assertThat(answer.statusCode()).as(answer.body()).isEqualTo(201);
    var stamped = metadata(data(answer));
    assertThat(stamped.path("author").asString()).isEqualTo("tom");
    assertThat(stamped.path("authorType").asString()).isEqualTo("USER");
    assertThat(stamped.path("writer").asString()).isEqualTo("slack-connector");
    assertThat(stamped.path("authorRoles").asString())
        .as("Tom's roles from his own entry, not the connector's")
        .isEqualTo("engineer,lead");
    assertThat(stamped.has("authorAsserted")).as("a credential vouched for it").isFalse();

    var stored =
        send(
            principals,
            "GET",
            "/api/v1/records/" + data(answer).path("id").asString() + "?scope=ch-general",
            null,
            SLACK.token());
    assertThat(stored.statusCode()).as(stored.body()).isEqualTo(200);
    assertThat(metadata(data(stored)).path("author").asString()).isEqualTo("tom");
    assertThat(metadata(data(stored)).path("writer").asString()).isEqualTo("slack-connector");
  }

  @Test
  void aDelegatedAgentDoesNotAcquireTheActedForUsersAuthorRoles() throws Exception {
    var answer =
        send(
            principals,
            "POST",
            "/api/v1/memories",
            remember(
                "The helper scheduled a reminder.",
                "scope",
                "ch-general",
                "agentId",
                "helper",
                "actingFor",
                "tom",
                "source",
                "slack"),
            SLACK.token());
    assertThat(answer.statusCode()).as(answer.body()).isEqualTo(201);
    var stamped = metadata(data(answer));
    assertThat(stamped.path("author").asString()).isEqualTo("helper");
    assertThat(stamped.path("authorType").asString()).isEqualTo("AGENT");
    assertThat(stamped.has("authorRoles"))
        .as("Tom's roles belong to Tom, not the delegated agent: " + stamped)
        .isFalse();
  }

  @Test
  void aUserWritingForThemselvesIsTheAuthorAndNoWriterIsRecorded() throws Exception {
    var answer =
        send(
            principals,
            "POST",
            "/api/v1/memories",
            remember("Alice prefers the aisle seat.", "scope", "alice"),
            ALICE.token());
    assertThat(answer.statusCode()).as(answer.body()).isEqualTo(201);
    var stamped = metadata(data(answer));
    assertThat(stamped.path("author").asString()).isEqualTo("alice");
    assertThat(stamped.path("authorType").asString()).isEqualTo("USER");
    assertThat(stamped.path("authorRoles").asString()).isEqualTo("vp");
    assertThat(stamped.has("writer")).isFalse();
    assertThat(stamped.has("authorAsserted")).isFalse();
  }

  @Test
  void underTheBootstrapTokenTheAssertedAuthorIsLabelledAsserted() throws Exception {
    var answer =
        send(
            token,
            "POST",
            "/api/v1/memories",
            remember("Dana is out on Monday.", "userId", "ch-team", "actingFor", "dana"),
            TOKEN);
    assertThat(answer.statusCode()).as(answer.body()).isEqualTo(201);
    var stamped = metadata(data(answer));
    assertThat(stamped.path("author").asString()).isEqualTo("dana");
    assertThat(stamped.path("writer").asString()).isEqualTo("ch-team");
    assertThat(stamped.path("authorAsserted").asString()).isEqualTo("true");
  }

  @Test
  void anAuthorKeyInTheRequestIsRefusedInEitherMode() throws Exception {
    for (var mode : List.of("principals", "token")) {
      var app = mode.equals("principals") ? principals : token;
      var bearer = mode.equals("principals") ? ALICE.token() : TOKEN;
      for (var key : List.of("author", "authorType", "authorRoles", "writer", "authorAsserted")) {
        var top =
            send(
                app,
                "POST",
                "/api/v1/memories",
                remember("Attributed by the request.", "userId", "alice", key, "mallory"),
                bearer);
        assertThat(top.statusCode()).as(mode + " " + key + ": " + top.body()).isEqualTo(400);
        var inMetadata =
            send(
                app,
                "POST",
                "/api/v1/memories",
                remember(
                    "Attributed by the request's metadata.",
                    "userId",
                    "alice",
                    "metadata",
                    Map.of(key, "mallory")),
                bearer);
        assertThat(inMetadata.statusCode())
            .as(mode + " metadata." + key + ": " + inMetadata.body())
            .isEqualTo(400);
      }
    }
  }

  @Test
  void aSessionTurnKeepsItsSpeakerThroughPromotion() throws Exception {
    var turn =
        send(
            principals,
            "POST",
            "/api/v1/sessions/thread-1/messages",
            body(
                "scope",
                "ch-general",
                "actingFor",
                "tom",
                "role",
                "user",
                "content",
                "I moved the retro to Thursday afternoon."),
            SLACK.token());
    assertThat(turn.statusCode()).as(turn.body()).isEqualTo(201);
    // Promoted by the connector acting for someone else: the memory is still Tom's.
    var promote =
        send(
            principals,
            "POST",
            "/api/v1/sessions/thread-1/promote?scope=ch-general&actingFor=priya",
            null,
            SLACK.token());
    assertThat(promote.statusCode()).as(promote.body()).isEqualTo(200);
    var records = send(principals, "GET", "/api/v1/records?scope=ch-general", null, SLACK.token());
    assertThat(records.statusCode()).as(records.body()).isEqualTo(200);
    JsonNode promoted = null;
    for (var record : data(records)) {
      if (record.path("text").asString().contains("retro")) {
        promoted = record;
      }
    }
    assertThat(promoted).as(records.body()).isNotNull();
    assertThat(metadata(promoted).path("author").asString()).isEqualTo("tom");
    assertThat(metadata(promoted).path("writer").asString()).isEqualTo("slack-connector");
  }

  @Test
  void forgetByAuthorRetiresOnlyThatAuthorsRecords() throws Exception {
    var ids = new ArrayList<String>();
    for (var who : List.of("dana", "dana", "eli")) {
      var answer =
          send(
              token,
              "POST",
              "/api/v1/memories",
              remember(
                  who
                      + " says the offsite is in "
                      + (ids.size() == 2 ? "Porto" : "Lyon " + ids.size())
                      + ".",
                  "userId",
                  "ch-offsite",
                  "actingFor",
                  who),
              TOKEN);
      assertThat(answer.statusCode()).as(answer.body()).isEqualTo(201);
      ids.add(data(answer).path("id").asString());
    }
    var preview =
        send(
            token,
            "POST",
            "/api/v1/memories/forget/preview",
            body("userId", "ch-offsite", "author", "dana"),
            TOKEN);
    assertThat(preview.statusCode()).as(preview.body()).isEqualTo(200);
    var listed = new ArrayList<String>();
    data(preview).path("ids").forEach(id -> listed.add(id.asString()));
    assertThat(listed).containsExactlyInAnyOrder(ids.get(0), ids.get(1));
    assertThat(data(preview).path("selector").asString()).isEqualTo("author=dana");

    var apply =
        send(
            token,
            "POST",
            "/api/v1/memories/forget/apply",
            body(
                "userId",
                "ch-offsite",
                "previewId",
                data(preview).path("previewId").asString(),
                "authority",
                "HUMAN"),
            TOKEN);
    assertThat(apply.statusCode()).as(apply.body()).isEqualTo(200);
    var records = send(token, "GET", "/api/v1/records?userId=ch-offsite", null, TOKEN);
    assertThat(records.statusCode()).as(records.body()).isEqualTo(200);
    for (var record : data(records)) {
      var current = record.path("validTo").isNull();
      if (record.path("text").asString().contains("Lyon")) {
        assertThat(current).as("Dana's record is retired: " + record).isFalse();
      } else {
        assertThat(current).as("Eli's record stays current: " + record).isTrue();
      }
    }
    assertThat(records.body()).contains("Porto");
  }
}
