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

import java.net.http.HttpHeaders;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The runner's header support (#340 scenario): extra request headers, and saving a response header.
 */
class RequestHeadersStepTest {

  private static ServerClient.Response response(String body, Map<String, List<String>> headers) {
    try {
      return new ServerClient.Response(
          200, body, ServerClient.JSON.readTree(body), HttpHeaders.of(headers, (k, v) -> true));
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  @Test
  void aSaveNamingAHeaderTakesThatHeadersValueAndAPathTakesTheBodys() {
    var r = response("{\"data\":{\"id\":\"m1\"}}", Map.of("Memory-Erasure-Epoch", List.of("3")));
    assertThat(ScenarioRunner.saved("header:Memory-Erasure-Epoch", r).asText()).isEqualTo("3");
    assertThat(ScenarioRunner.saved("data.id", r).asText()).isEqualTo("m1");
    assertThat(ScenarioRunner.saved("header:Absent", r).isMissingNode()).isTrue();
  }

  @Test
  void aRequestStepsHeadersAreReadInOrder() throws Exception {
    var headers =
        ScenarioRunner.headersOf(
            ServerClient.JSON.readTree(
                "{\"If-Erasure-Epoch\": \"0\", \"X-Erasure-Credential\": \"s\"}"));
    assertThat(headers)
        .containsExactly(
            Map.entry("If-Erasure-Epoch", "0"), Map.entry("X-Erasure-Credential", "s"));
    assertThat(ScenarioRunner.headersOf(ServerClient.JSON.missingNode())).isEmpty();
  }

  @Test
  void aRememberStepsHeadersLeaveItsBody() throws Exception {
    var args =
        ServerClient.JSON.readTree(
            "{\"userId\": \"ivy\", \"text\": \"t\", \"headers\": {\"X-Trust-Credential\": \"s\"}}");
    var body = ScenarioRunner.rememberBody(args);
    assertThat(body.has("headers")).isFalse();
    assertThat(body.path("memoryType").asText()).isEqualTo("semantic");
    assertThat(ScenarioRunner.headersOf(args.path("headers")))
        .containsExactly(Map.entry("X-Trust-Credential", "s"));
  }
}
