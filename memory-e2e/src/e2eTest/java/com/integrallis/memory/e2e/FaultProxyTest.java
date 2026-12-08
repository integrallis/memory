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
package com.integrallis.memory.e2e;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * The faults {@link FaultProxy} applies, as request rewrites, without a server: what each named
 * fault changes in a request, and that it changes nothing else (#186).
 */
class FaultProxyTest {

  private static final Map<String, FaultProxy.Owner> OWNERS =
      Map.of("m1", new FaultProxy.Owner("dana", Optional.empty()));

  private static FaultProxy.Request get(String path, String query) {
    return new FaultProxy.Request("GET", path, query, new byte[0]);
  }

  @Test
  void noFaultForwardsEveryRequestUnchanged() {
    var request = get("/api/v1/memories/semantic/m1", "userId=jordan&agentId=planner");

    assertThat(FaultProxy.Fault.NONE.apply(request, OWNERS)).isEqualTo(request);
  }

  @Test
  void byIdIgnoresCallerReadsAsTheOwnersUserKeepingTheAgent() {
    var rewritten =
        FaultProxy.Fault.BY_ID_IGNORES_CALLER.apply(
            get("/api/v1/memories/semantic/m1", "userId=jordan&agentId=planner"), OWNERS);

    assertThat(rewritten.rawQuery()).isEqualTo("userId=dana&agentId=planner");
    assertThat(rewritten.path()).isEqualTo("/api/v1/memories/semantic/m1");
  }

  @Test
  void byIdIgnoresCallerDropsTheCallersNamespaceForAnOwnerInTheDefaultOne() {
    var rewritten =
        FaultProxy.Fault.BY_ID_IGNORES_CALLER.apply(
            new FaultProxy.Request(
                "DELETE",
                "/api/v1/memories/semantic/m1",
                "userId=jordan&namespace=acme&agentId=planner",
                new byte[0]),
            OWNERS);

    assertThat(rewritten.rawQuery()).isEqualTo("userId=dana&agentId=planner");
  }

  @Test
  void byIdIgnoresCallerRewritesAnUpdatesBodyIdentity() throws Exception {
    var body =
        "{\"userId\":\"jordan\",\"agentId\":\"planner\",\"text\":\"t\"}"
            .getBytes(StandardCharsets.UTF_8);
    var rewritten =
        FaultProxy.Fault.BY_ID_IGNORES_CALLER.apply(
            new FaultProxy.Request("PUT", "/api/v1/memories/semantic/m1", null, body), OWNERS);

    var json = ServerClient.JSON.readTree(rewritten.body());
    assertThat(json.path("userId").asText()).isEqualTo("dana");
    assertThat(json.path("agentId").asText()).isEqualTo("planner");
    assertThat(json.path("text").asText()).isEqualTo("t");
  }

  @Test
  void aRequestNamingNoUserIsLeftAloneSoTheRouteStillRefusesIt() throws Exception {
    // #598: the #175 defect found the record by id alone, but a by-id request naming no user is
    // refused for that before any lookup (scenario 07 step 6 expects 400). The fault must not
    // supply the user the caller left out, in the query or in a body.
    var noUser = get("/api/v1/memories/semantic/m1", "namespace=acme");
    var noUserBody =
        new FaultProxy.Request(
            "PUT",
            "/api/v1/memories/semantic/m1",
            null,
            "{\"namespace\":\"acme\",\"text\":\"t\"}".getBytes(StandardCharsets.UTF_8));

    for (var fault : FaultProxy.Fault.values()) {
      assertThat(fault.apply(noUser, OWNERS)).as(fault.name()).isEqualTo(noUser);
      assertThat(fault.apply(noUserBody, OWNERS)).as(fault.name()).isEqualTo(noUserBody);
    }
  }

  @Test
  void eachOneMethodFaultRewritesThatMethodOnly() {
    var query = "userId=jordan&namespace=acme";
    var body = "{\"userId\":\"jordan\",\"text\":\"t\"}".getBytes(StandardCharsets.UTF_8);
    var getRequest = get("/api/v1/memories/semantic/m1", query);
    var deleteRequest =
        new FaultProxy.Request("DELETE", "/api/v1/memories/semantic/m1", query, new byte[0]);
    var putRequest = new FaultProxy.Request("PUT", "/api/v1/memories/semantic/m1", null, body);

    var put = FaultProxy.Fault.BY_ID_PUT_IGNORES_CALLER;
    assertThat(put.apply(getRequest, OWNERS)).isEqualTo(getRequest);
    assertThat(put.apply(deleteRequest, OWNERS)).isEqualTo(deleteRequest);
    assertThat(put.apply(putRequest, OWNERS)).isNotEqualTo(putRequest);

    var delete = FaultProxy.Fault.BY_ID_DELETE_IGNORES_CALLER;
    assertThat(delete.apply(getRequest, OWNERS)).isEqualTo(getRequest);
    assertThat(delete.apply(putRequest, OWNERS)).isEqualTo(putRequest);
    assertThat(delete.apply(deleteRequest, OWNERS).rawQuery()).isEqualTo("userId=dana");
  }

  @Test
  void theRewriteLogStatesWhatChangedTheQueryOrForAPutTheBody() {
    var get = get("/api/v1/memories/semantic/m1", "userId=jordan");
    var put =
        new FaultProxy.Request(
            "PUT",
            "/api/v1/memories/semantic/m1",
            null,
            "{\"userId\":\"jordan\"}".getBytes(StandardCharsets.UTF_8));

    assertThat(
            FaultProxy.describeChange(
                get, FaultProxy.Fault.BY_ID_IGNORES_CALLER.apply(get, OWNERS)))
        .isEqualTo("?userId=jordan -> ?userId=dana");
    assertThat(
            FaultProxy.describeChange(
                put, FaultProxy.Fault.BY_ID_IGNORES_CALLER.apply(put, OWNERS)))
        .isEqualTo("body {\"userId\":\"jordan\"} -> {\"userId\":\"dana\"}");
  }

  @Test
  void byIdIgnoresCallerLeavesOtherRoutesAndUnknownIdsAlone() {
    var search =
        new FaultProxy.Request(
            "POST",
            "/api/v1/memories/search",
            null,
            "{\"userId\":\"jordan\"}".getBytes(StandardCharsets.UTF_8));
    var unknown = get("/api/v1/memories/semantic/m2", "userId=jordan&agentId=planner");
    var write =
        new FaultProxy.Request(
            "POST",
            "/api/v1/memories",
            null,
            "{\"userId\":\"jordan\"}".getBytes(StandardCharsets.UTF_8));

    assertThat(FaultProxy.Fault.BY_ID_IGNORES_CALLER.apply(search, OWNERS)).isEqualTo(search);
    assertThat(FaultProxy.Fault.BY_ID_IGNORES_CALLER.apply(unknown, OWNERS)).isEqualTo(unknown);
    assertThat(FaultProxy.Fault.BY_ID_IGNORES_CALLER.apply(write, OWNERS)).isEqualTo(write);
  }

  @Test
  void aCreatedMemorysOwnerIsReadFromTheWriteAndItsAnswer() throws Exception {
    var owner =
        FaultProxy.ownerOf(
            new FaultProxy.Request(
                "POST",
                "/api/v1/memories",
                null,
                "{\"userId\":\"dana\",\"namespace\":\"acme\",\"agentId\":\"planner\"}"
                    .getBytes(StandardCharsets.UTF_8)),
            201,
            "{\"data\":{\"id\":\"m9\"}}".getBytes(StandardCharsets.UTF_8));

    assertThat(owner).contains(Map.entry("m9", new FaultProxy.Owner("dana", Optional.of("acme"))));
    assertThat(
            FaultProxy.ownerOf(
                new FaultProxy.Request(
                    "POST", "/api/v1/memories", null, "{}".getBytes(StandardCharsets.UTF_8)),
                400,
                "{}".getBytes(StandardCharsets.UTF_8)))
        .isEmpty();
  }

  private static byte[] utf8(String text) {
    return text.getBytes(StandardCharsets.UTF_8);
  }

  private static FaultProxy.Request search(String body) {
    return new FaultProxy.Request("POST", "/api/v1/memories/search", null, utf8(body));
  }

  @Test
  void recallRankInvertedReversesARecallsResultsAndNothingElse() throws Exception {
    var answer = utf8("{\"success\":true,\"data\":[{\"id\":\"a\"},{\"id\":\"b\"}]}");
    var one = utf8("{\"data\":[{\"id\":\"a\"}]}");
    var fault = FaultProxy.Fault.RECALL_RANK_INVERTED;

    var reversed = ServerClient.JSON.readTree(fault.answer(search("{}"), 200, answer, Map.of()));

    assertThat(reversed.path("data").get(0).path("id").asText()).isEqualTo("b");
    assertThat(reversed.path("data").get(1).path("id").asText()).isEqualTo("a");
    assertThat(reversed.path("success").asBoolean()).isTrue();
    assertThat(fault.answer(search("{}"), 200, one, Map.of())).isSameAs(one);
    assertThat(fault.answer(search("{}"), 400, answer, Map.of())).isSameAs(answer);
    assertThat(fault.answer(get("/api/v1/memories/semantic/m1", null), 200, answer, Map.of()))
        .isSameAs(answer);
  }

  @Test
  void recallCacheAnswersAnIdenticalRecallWithTheFirstAnswer() {
    var earlier = new java.util.HashMap<String, byte[]>();
    var fault = FaultProxy.Fault.RECALL_CACHE_NEVER_INVALIDATED;
    var first = utf8("{\"data\":[\"old\"]}");
    var second = utf8("{\"data\":[\"new\"]}");
    var other = utf8("{\"data\":[\"other\"]}");

    assertThat(fault.answer(search("{\"q\":1}"), 200, first, earlier)).isSameAs(first);
    assertThat(fault.answer(search("{\"q\":1}"), 200, second, earlier)).isSameAs(first);
    assertThat(fault.answer(search("{\"q\":2}"), 200, other, earlier)).isSameAs(other);
    var read = get("/api/v1/projection/MEMORY.md", "userId=kai");
    assertThat(fault.answer(read, 200, second, earlier)).isSameAs(second);
  }

  @Test
  void projectionCacheAnswersAnIdenticalReadWithTheFirstRendering() {
    var earlier = new java.util.HashMap<String, byte[]>();
    var fault = FaultProxy.Fault.PROJECTION_CACHE_NEVER_INVALIDATED;
    var first = utf8("old");
    var second = utf8("new");

    assertThat(fault.answer(get("/api/v1/projection/MEMORY.md", "userId=kai"), 200, first, earlier))
        .isSameAs(first);
    assertThat(
            fault.answer(get("/api/v1/projection/MEMORY.md", "userId=kai"), 200, second, earlier))
        .isSameAs(first);
    assertThat(
            fault.answer(get("/api/v1/projection/MEMORY.md", "userId=bob"), 200, second, earlier))
        .isSameAs(second);
    assertThat(fault.answer(search("{}"), 200, second, earlier)).isSameAs(second);
  }

  @Test
  void eventDatedInTheFutureDatesAnUndatedEventAndLeavesADatedOneAlone() throws Exception {
    var fault = FaultProxy.Fault.EVENT_DATED_IN_THE_FUTURE;
    var undated =
        new FaultProxy.Request("POST", "/api/v1/events", null, utf8("{\"userId\":\"dora\"}"));
    var dated =
        new FaultProxy.Request(
            "POST",
            "/api/v1/events",
            null,
            utf8("{\"userId\":\"dora\",\"occurredAt\":\"2026-01-01T00:00:00Z\"}"));

    var json = ServerClient.JSON.readTree(fault.apply(undated, Map.of()).body());

    assertThat(json.path("occurredAt").asText()).isEqualTo("2100-01-01T00:00:00Z");
    assertThat(json.path("userId").asText()).isEqualTo("dora");
    assertThat(fault.apply(dated, Map.of())).isSameAs(dated);
    var recall = search("{}");
    assertThat(fault.apply(recall, Map.of())).isSameAs(recall);
  }

  @Test
  void trustRulesNotAppliedStripsAWritesSourceAndWithholdsItsCredential() throws Exception {
    var fault = FaultProxy.Fault.TRUST_RULES_NOT_APPLIED;
    var write =
        new FaultProxy.Request(
            "POST",
            "/api/v1/memories",
            null,
            utf8("{\"userId\":\"ivy\",\"source\":\"hr-system\",\"text\":\"t\"}"));
    var unsourced =
        new FaultProxy.Request("POST", "/api/v1/memories", null, utf8("{\"userId\":\"ivy\"}"));
    var resolve =
        new FaultProxy.Request(
            "POST", "/api/v1/review/r1/resolve", null, utf8("{\"source\":\"hr-system\"}"));

    var json = ServerClient.JSON.readTree(fault.apply(write, Map.of()).body());

    assertThat(json.has("source")).isFalse();
    assertThat(json.path("userId").asText()).isEqualTo("ivy");
    assertThat(json.path("text").asText()).isEqualTo("t");
    assertThat(fault.withheldHeaders(write)).containsExactly("x-trust-credential");
    assertThat(fault.apply(unsourced, Map.of())).isSameAs(unsourced);
    assertThat(fault.apply(resolve, Map.of())).isSameAs(resolve);
    assertThat(fault.withheldHeaders(resolve)).isEmpty();
  }

  @Test
  void staleAcceptAnswersOkTurnsOnlyAnAcceptsConflictInto200() {
    var fault = FaultProxy.Fault.STALE_ACCEPT_ANSWERS_OK;
    var accept =
        new FaultProxy.Request(
            "POST", "/api/v1/dreaming/proposals/p1/accept", "userId=erin", new byte[0]);
    var reject =
        new FaultProxy.Request(
            "POST", "/api/v1/dreaming/proposals/p1/reject", "userId=erin", new byte[0]);

    assertThat(fault.status(accept, 409)).isEqualTo(200);
    assertThat(fault.status(accept, 404)).isEqualTo(404);
    assertThat(fault.status(accept, 200)).isEqualTo(200);
    assertThat(fault.status(reject, 409)).isEqualTo(409);
    assertThat(FaultProxy.Fault.NONE.status(accept, 409)).isEqualTo(409);
  }
}
