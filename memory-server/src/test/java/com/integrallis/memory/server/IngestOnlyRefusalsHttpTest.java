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
 * #698: a refusal answers a request that only a service's {@code ingest} capability admitted
 * without telling it what the partition holds. Over a real socket against the server booted as it
 * is packaged, with the admission quota and the claim limit on.
 *
 * <ul>
 *   <li>Past the writer's quota, an ingest-only write is 429 whether or not its text is already
 *       stored. An exact duplicate is not counted, so it was admitted (201) where a wrong guess was
 *       refused: a yes/no oracle on the partition's content.
 *   <li>Every refusal of such a request carries one generic body, naming no record: the claim
 *       limit's 409 named the record it refused, and a quota refusal names the writer's count.
 * </ul>
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class IngestOnlyRefusalsHttpTest {

  private static final tools.jackson.databind.json.JsonMapper JSON =
      tools.jackson.databind.json.JsonMapper.builder().build();

  /** A connector that administers channel membership. */
  static final Entry SLACK =
      entry(
          "r698Slack001",
          "slack-connector",
          "service",
          Map.of(
              "tenants", List.of("acme"),
              "partitions", List.of("ch-*"),
              "capabilities", List.of("membership:admin"),
              "authorities", List.of("HUMAN")));

  /** A history importer: writes for anyone, never a member of anything. */
  static final Entry IMPORTER =
      entry(
          "r698Import01",
          "slack-importer",
          "service",
          Map.of(
              "tenants", List.of("acme"),
              "partitions", List.of("ch-*"),
              "actsFor", List.of("*"),
              "capabilities", List.of("ingest"),
              "sources", List.of("slack"),
              "authorities", List.of("HUMAN")));

  static final Entry TOM =
      entry(
          "r698Tom00001",
          "u-tom",
          "user",
          Map.of(
              "tenants", List.of("acme"),
              "partitions", List.of("ch-*"),
              "authorities", List.of("HUMAN")));

  @TempDir static Path temp;

  private ConfigurableApplicationContext app;

  @BeforeAll
  void start() throws Exception {
    var file = temp.resolve("principals.json");
    write(file, fields(List.of(SLACK, IMPORTER, TOM)));
    app =
        boot(
            "--memory.server.token=",
            "--memory.server.auth=principals",
            "--memory.server.principals.file=" + file,
            "--memory.server.data-dir=" + temp.resolve("data"),
            "--memory.server.admission.quota.max-per-writer=2",
            "--memory.server.claims.max-per-record=1");
  }

  @AfterAll
  void stop() {
    if (app != null) {
      app.close();
    }
  }

  private HttpResponse<String> store(String scope, String text, Entry as) throws Exception {
    var request = remember(text, "scope", scope);
    if (as == IMPORTER) {
      request.put("source", "slack");
    }
    return send(app, "POST", "/api/v1/memories", request, as.token());
  }

  private void member(String scope, String who) throws Exception {
    var added =
        send(
            app,
            "PUT",
            "/api/v1/partitions/" + scope + "/members/" + who,
            body("role", "MEMBER"),
            SLACK.token());
    assertThat(added.statusCode()).as(added.body()).isEqualTo(200);
  }

  /** The status, the headers and the body of an answer, without what differs per request. */
  private static String shape(HttpResponse<String> answer) {
    var headers = new java.util.TreeMap<String, List<String>>(answer.headers().map());
    headers.remove("date");
    headers.remove("content-length");
    var body = JSON.readTree(answer.body());
    if (body instanceof tools.jackson.databind.node.ObjectNode object) {
      object.remove("timestamp");
    }
    return answer.statusCode() + " " + headers + " " + body;
  }

  @Test
  void pastTheQuotaAnIngestOnlyWriteIs429WhetherOrNotItsTextIsStored() throws Exception {
    var scope = "ch-quota";
    member(scope, "u-tom");
    var secret = "The merger code name is Bluebird.";
    assertThat(store(scope, secret, TOM).statusCode()).isEqualTo(201);
    // The importer has its own two-record quota, independent of the member's write (#725).
    assertThat(store(scope, "Imported: lunch moved to noon.", IMPORTER).statusCode())
        .isEqualTo(201);
    assertThat(store(scope, "Imported: standup is cancelled.", IMPORTER).statusCode())
        .isEqualTo(201);
    var full = store(scope, "Imported: the office is closed.", IMPORTER);
    assertThat(full.statusCode()).as(full.body()).isEqualTo(429);

    var right = store(scope, secret, IMPORTER);
    var wrong = store(scope, "The merger code name is Redwing.", IMPORTER);
    var ownRepeat = store(scope, "Imported: lunch moved to noon.", IMPORTER);
    assertThat(right.statusCode()).as("an exact guess: " + right.body()).isEqualTo(429);
    assertThat(shape(right)).isEqualTo(shape(wrong));
    assertThat(shape(ownRepeat)).isEqualTo(shape(wrong));
    assertThat(right.body()).doesNotContain("Bluebird").doesNotContain("quota");

    // A member is told what it may read: its exact duplicate is not refused and not counted
    // (#456 review), unchanged.
    var memberRepeat = store(scope, secret, TOM);
    assertThat(memberRepeat.statusCode()).as(memberRepeat.body()).isEqualTo(201);
    assertThat(memberRepeat.headers().firstValue("Memory-Decision")).contains("EXACT_DUPLICATE");
  }

  /**
   * Review of #718: an exact duplicate that cost nothing showed on the NEXT write. With a quota of
   * two and one record stored, a right guess left room (the next write 201) where a wrong guess
   * filled it (429). An ingest-only duplicate is now counted as new text is, so the write after a
   * right guess and after a wrong one answer alike.
   */
  @Test
  void theWriteAfterAGuessAnswersAlikeWhetherTheGuessWasRight() throws Exception {
    var secret = "The merger code name is Bluebird.";
    var after = new java.util.ArrayList<String>();
    for (var guess : List.of(secret, "The merger code name is Redwing.")) {
      var scope = guess.equals(secret) ? "ch-next-right" : "ch-next-wrong";
      member(scope, "u-tom");
      assertThat(store(scope, secret, TOM).statusCode()).isEqualTo(201);
      var guessed = store(scope, guess, IMPORTER);
      assertThat(guessed.statusCode()).as(scope + ": " + guessed.body()).isEqualTo(201);
      var next = store(scope, "Imported: a line after the guess.", IMPORTER);
      assertThat(next.statusCode()).as(next.body()).isEqualTo(201);
      var full = store(scope, "Imported: one more line.", IMPORTER);
      assertThat(full.statusCode()).as(full.body()).isEqualTo(429);
      after.add(shape(guessed) + " | " + shape(next) + " | " + shape(full));
    }
    assertThat(after.get(0)).isEqualTo(after.get(1));
    assertThat(after.get(1)).contains("429");
  }

  /**
   * Every refusal of an ingest-only request carries the one generic body, whatever raised it: here
   * a route's own 400 (half a claim key), raised after the partition was admitted and answered by
   * an exception handler, the path the claim limit's 409 takes too. A member keeps the message.
   */
  @Test
  void everyRefusalOfAnIngestOnlyRequestCarriesTheGenericBody() throws Exception {
    var scope = "ch-refusals";
    member(scope, "u-tom");
    var half = remember("Jordan works somewhere.", "scope", scope, "source", "slack");
    half.put("subject", "Jordan");
    var refused = send(app, "POST", "/api/v1/memories", half, IMPORTER.token());
    assertThat(refused.statusCode()).as(refused.body()).isEqualTo(400);
    assertThat(JSON.readTree(refused.body()).path("error").asString())
        .isEqualTo(
            "refused; nothing of the partition is returned to a credential that is not a member"
                + " of it");

    half.remove("source");
    var byMember = send(app, "POST", "/api/v1/memories", half, TOM.token());
    assertThat(byMember.statusCode()).as(byMember.body()).isEqualTo(400);
    assertThat(byMember.body()).contains("predicate");
  }
}
