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
}
