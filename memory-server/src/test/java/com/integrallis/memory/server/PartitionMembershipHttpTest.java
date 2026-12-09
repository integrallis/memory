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

/**
 * Partition membership over REST, slice S3 of #459 (docs/proposals/credential-identity.md sections
 * 3.3, 6.2, 6.3 and 6.4), over a real socket against the server booted as it is packaged with
 * per-principal credentials and a data directory.
 *
 * <p>A credential whose {@code partitions} allow {@code ch-*} still reaches a channel only through
 * membership: with no ACL (owner decision D2) only the person the partition is named after and a
 * service acting as itself reach it; with one, the effective principal needs a role. A connector
 * acting for a user reaches only what that user reaches. The gate holds on every route family that
 * names a partition: search, writes, reads by id, records, sessions, events and forget.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PartitionMembershipHttpTest {

  private static final List<String> HUMAN = List.of("HUMAN");

  /** A connector that mirrors channel membership, writing for the people it lists. */
  static final Entry SLACK =
      entry(
          "s3Slack00001",
          "slack-connector",
          "service",
          Map.of(
              "tenants", List.of("acme"),
              "partitions", List.of("ch-*"),
              "actsFor", List.of("u-tom", "u-mei"),
              "capabilities", List.of("membership:admin"),
              "sources", List.of("slack"),
              "authorities", HUMAN));

  /** A history importer: writes for anyone, never a member of anything. */
  static final Entry IMPORTER =
      entry(
          "s3Import0001",
          "slack-importer",
          "service",
          Map.of(
              "tenants", List.of("acme"),
              "partitions", List.of("ch-*"),
              "actsFor", List.of("*"),
              "capabilities", List.of("ingest"),
              "sources", List.of("slack"),
              "authorities", HUMAN));

  static final Entry TOM =
      entry(
          "s3Tom0000001",
          "u-tom",
          "user",
          Map.of(
              "tenants", List.of("acme"),
              "partitions", List.of("ch-*"),
              "agents", List.of("tom-assistant"),
              "authorities", HUMAN));

  static final Entry MEI =
      entry(
          "s3Mei0000001",
          "u-mei",
          "user",
          Map.of("tenants", List.of("acme"), "partitions", List.of("ch-*"), "authorities", HUMAN));

  static final Entry ASSISTANT =
      entry(
          "s3Assist0001",
          "tom-assistant",
          "agent",
          Map.of(
              "tenants", List.of("acme"),
              "partitions", List.of("u-tom", "ch-*"),
              "authorities", List.of("AGENT")));

  static final Entry VICTOR =
      entry(
          "s3Victor0001",
          "guest-victor",
          "agent",
          Map.of(
              "tenants", List.of("acme"),
              "partitions", List.of("ch-*"),
              "authorities", List.of("AGENT", "HUMAN")));

  @TempDir static Path temp;

  private ConfigurableApplicationContext app;

  @BeforeAll
  void start() throws Exception {
    var file = temp.resolve("principals.json");
    write(file, fields(List.of(SLACK, IMPORTER, TOM, MEI, ASSISTANT, VICTOR)));
    app =
        boot(
            "--memory.server.token=",
            "--memory.server.auth=principals",
            "--memory.server.principals.file=" + file,
            "--memory.server.data-dir=" + temp.resolve("data"),
            "--memory.server.events.enabled=true");
  }

  @AfterAll
  void stop() {
    if (app != null) {
      app.close();
    }
  }

  private HttpResponse<String> call(String method, String path, Object body, Entry as)
      throws Exception {
    return send(app, method, path, body, as.token());
  }

  private HttpResponse<String> search(String scope, Entry as, Object... more) throws Exception {
    var request = body("scope", scope, "query", "What was agreed?", "limit", 10);
    request.putAll(body(more));
    return call("POST", "/api/v1/memories/search", request, as);
  }

  private HttpResponse<String> member(String scope, String who, String role) throws Exception {
    return call(
        "PUT", "/api/v1/partitions/" + scope + "/members/" + who, body("role", role), SLACK);
  }

  @Test
  void aChannelWithNoAclIsReachableOnlyByAServiceActingAsItself() throws Exception {
    var written =
        call(
            "POST",
            "/api/v1/memories",
            remember(
                "Mei and Priya agreed a hiring freeze.", "scope", "ch-board", "source", "slack"),
            SLACK);
    assertThat(written.statusCode()).as(written.body()).isEqualTo(201);

    assertThat(search("ch-board", SLACK).statusCode()).isEqualTo(200);
    for (var as : List.of(TOM, MEI, ASSISTANT, VICTOR)) {
      var refused = search("ch-board", as);
      assertThat(refused.statusCode())
          .as(as.fields().get("id") + ": " + refused.body())
          .isEqualTo(403);
      assertThat(refused.body()).doesNotContain("hiring freeze");
    }
    // The intersection (section 3.3): acting for Tom reaches only what Tom reaches.
    var actingForTom = search("ch-board", SLACK, "actingFor", "u-tom");
    assertThat(actingForTom.statusCode()).as(actingForTom.body()).isEqualTo(403);
    // The person a partition is named after still reaches it without an ACL.
    assertThat(search("u-tom", TOM).statusCode()).isEqualTo(200);
  }

  @Test
  void membershipAddedAndRemovedThroughTheAdminRoutesGatesEveryRouteFamily() throws Exception {
    var scope = "ch-leadership";
    assertThat(member(scope, "u-mei", "MEMBER").statusCode()).isEqualTo(200);
    assertThat(member(scope, "slack-connector", "MEMBER").statusCode()).isEqualTo(200);
    var written =
        call(
            "POST",
            "/api/v1/memories",
            remember("The board approved the Beacon budget.", "scope", scope, "source", "slack"),
            SLACK);
    assertThat(written.statusCode()).as(written.body()).isEqualTo(201);
    var id = data(written).path("id").asString();

    var listed = call("GET", "/api/v1/partitions/" + scope + "/members", null, SLACK);
    assertThat(listed.statusCode()).isEqualTo(200);
    assertThat(data(listed).path("kind").asString()).isEqualTo("SHARED");
    assertThat(data(listed).path("entries").path("u-mei").asString()).isEqualTo("MEMBER");

    // A member reaches the channel on every route family; Tom, whose credential allows ch-*,
    // reaches it on none.
    for (var as : List.of(MEI, TOM)) {
      var expected = as == MEI ? 200 : 403;
      var label = as.fields().get("id") + " ";
      assertThat(search(scope, as).statusCode()).as(label + "search").isEqualTo(expected);
      assertThat(
              call("GET", "/api/v1/memories/semantic/" + id + "?scope=" + scope, null, as)
                  .statusCode())
          .as(label + "get")
          .isEqualTo(expected);
      assertThat(call("GET", "/api/v1/records?scope=" + scope, null, as).statusCode())
          .as(label + "records")
          .isEqualTo(expected);
      assertThat(
              call(
                      "POST",
                      "/api/v1/memories/forget/preview",
                      body("scope", scope, "type", "semantic"),
                      as)
                  .statusCode())
          .as(label + "forget preview")
          .isEqualTo(expected);
      var turn =
          call(
              "POST",
              "/api/v1/sessions/s3-" + as.fields().get("id") + "/messages",
              body("scope", scope, "role", "user", "content", "Morning."),
              as);
      if (as == MEI) {
        assertThat(turn.statusCode()).as(label + "session " + turn.body()).isBetween(200, 201);
      } else {
        assertThat(turn.statusCode()).as(label + "session " + turn.body()).isEqualTo(403);
      }
      var event =
          call(
              "POST",
              "/api/v1/events",
              body(
                  "scope",
                  scope,
                  "subject",
                  "beacon",
                  "predicate",
                  "budget.*",
                  "reason",
                  "corrected",
                  "authority",
                  "HUMAN"),
              as);
      if (as == MEI) {
        assertThat(event.statusCode()).as(label + "event " + event.body()).isNotEqualTo(403);
      } else {
        assertThat(event.statusCode()).as(label + "event " + event.body()).isEqualTo(403);
      }
      var remember =
          call("POST", "/api/v1/memories", remember("Tom was here.", "scope", scope), as);
      assertThat(remember.statusCode())
          .as(label + "remember " + remember.body())
          .isEqualTo(as == MEI ? 201 : 403);
    }

    // A reader reads and does not write.
    assertThat(member(scope, "u-tom", "READER").statusCode()).isEqualTo(200);
    assertThat(search(scope, TOM).statusCode()).isEqualTo(200);
    assertThat(search(scope, TOM).body()).contains("Beacon budget");
    var readerWrite =
        call("POST", "/api/v1/memories", remember("Tom writes anyway.", "scope", scope), TOM);
    assertThat(readerWrite.statusCode()).as(readerWrite.body()).isEqualTo(403);

    // The connector acting for a member reaches the channel; acting for a reader, it reads only.
    assertThat(search(scope, SLACK, "actingFor", "u-mei").statusCode()).isEqualTo(200);
    assertThat(search(scope, SLACK, "actingFor", "u-tom").statusCode()).isEqualTo(200);
    var forTom =
        call(
            "POST",
            "/api/v1/memories",
            remember("Said by Tom.", "scope", scope, "actingFor", "u-tom", "source", "slack"),
            SLACK);
    assertThat(forTom.statusCode()).as(forTom.body()).isEqualTo(403);

    // Removed, Tom is refused again.
    var removed = call("DELETE", "/api/v1/partitions/" + scope + "/members/u-tom", null, SLACK);
    assertThat(removed.statusCode()).isEqualTo(200);
    assertThat(data(removed).path("entries").has("u-tom")).isFalse();
    assertThat(search(scope, TOM).statusCode()).isEqualTo(403);
    assertThat(search(scope, SLACK, "actingFor", "u-tom").statusCode()).isEqualTo(403);
    assertThat(
            call("GET", "/api/v1/partitions/" + scope + "/members/u-tom", null, SLACK).statusCode())
        .isEqualTo(404);
  }

  @Test
  void membershipAdministrationIsRefusedToAMemberAndOpenToAnOwner() throws Exception {
    var scope = "ch-ops";
    assertThat(member(scope, "u-mei", "MEMBER").statusCode()).isEqualTo(200);
    var byMember =
        call("PUT", "/api/v1/partitions/" + scope + "/members/u-tom", body("role", "MEMBER"), MEI);
    assertThat(byMember.statusCode()).as(byMember.body()).isEqualTo(403);
    assertThat(call("GET", "/api/v1/partitions/" + scope + "/members", null, MEI).statusCode())
        .isEqualTo(403);
    assertThat(search(scope, TOM).statusCode()).isEqualTo(403);

    // An owner entry administers the ACL.
    assertThat(member(scope, "u-mei", "OWNER").statusCode()).isEqualTo(200);
    var byOwner =
        call("PUT", "/api/v1/partitions/" + scope + "/members/u-tom", body("role", "MEMBER"), MEI);
    assertThat(byOwner.statusCode()).as(byOwner.body()).isEqualTo(200);
    assertThat(search(scope, TOM).statusCode()).isEqualTo(200);

    // A person administers their own partition: Tom opens it to his assistant credential, which
    // until then is refused even though its allowlist names u-tom.
    assertThat(search("u-tom", ASSISTANT).statusCode()).isEqualTo(403);
    var opened =
        call("PUT", "/api/v1/partitions/u-tom/members/tom-assistant", body("role", "MEMBER"), TOM);
    assertThat(opened.statusCode()).as(opened.body()).isEqualTo(200);
    assertThat(data(opened).path("kind").asString()).isEqualTo("PERSON");
    assertThat(search("u-tom", ASSISTANT).statusCode()).isEqualTo(200);
    assertThat(search("u-tom", TOM).statusCode()).isEqualTo(200);
    // Tom does not administer someone else's partition.
    assertThat(
            call("PUT", "/api/v1/partitions/u-mei/members/u-tom", body("role", "MEMBER"), TOM)
                .statusCode())
        .isEqualTo(403);
  }

  @Test
  void aGuestReachesItsOwnChannelOnlyAndIngestWritesButNeverReads() throws Exception {
    assertThat(member("ch-atlas-partners", "guest-victor", "GUEST").statusCode()).isEqualTo(200);
    assertThat(member("ch-atlas-eng", "u-tom", "MEMBER").statusCode()).isEqualTo(200);
    var guestWrite =
        call(
            "POST",
            "/api/v1/memories",
            remember("The partner demo is on Friday.", "scope", "ch-atlas-partners"),
            VICTOR);
    assertThat(guestWrite.statusCode()).as(guestWrite.body()).isEqualTo(201);
    assertThat(search("ch-atlas-partners", VICTOR).statusCode()).isEqualTo(200);
    assertThat(search("ch-atlas-eng", VICTOR).statusCode()).isEqualTo(403);

    // Ingestion attributes a message to its speaker whether or not the speaker is a member.
    var ingested =
        call(
            "POST",
            "/api/v1/memories",
            remember(
                "Historic: the ledger cutover slipped.",
                "scope",
                "ch-atlas-eng",
                "actingFor",
                "u-departed",
                "source",
                "slack"),
            IMPORTER);
    assertThat(ingested.statusCode()).as(ingested.body()).isEqualTo(201);
    assertThat(search("ch-atlas-eng", IMPORTER, "actingFor", "u-departed").statusCode())
        .isEqualTo(403);
    assertThat(search("ch-atlas-eng", IMPORTER).statusCode()).isEqualTo(403);
    assertThat(search("ch-atlas-eng", TOM).body()).contains("ledger cutover slipped");
  }
}
