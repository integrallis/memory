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
package com.integrallis.memory.server.access;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.inference.Embedder;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.json.JsonMapper;

/**
 * #187 over a real socket: a representative endpoint of every controller refuses a request without
 * the token and one with a wrong token (401, no body), and serves one with the right token.
 *
 * <p>Events and erasure are switched on here so that their endpoints can answer 200 rather than the
 * 409 and 404 they give while disabled; that is the only reason for those two properties.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "memory.server.events.enabled=true",
      "memory.server.erasure.enabled=true",
      "memory.server.erasure.shared-secret=correct-horse"
    })
@ActiveProfiles("test")
class ApiAuthHttpTest {

  @TestConfiguration
  static class Toys {
    @Bean
    Embedder embedder() {
      return new Embedder() {
        @Override
        public float[] embed(String text) {
          var vector = new float[8];
          vector[Math.floorMod(text.hashCode(), 8)] = 1;
          return vector;
        }

        @Override
        public int dimension() {
          return 8;
        }
      };
    }
  }

  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final HttpClient HTTP =
      HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

  /** One representative request per controller under {@code /api/v1}. */
  record Call(
      String controller,
      String method,
      String path,
      Object body,
      Map<String, String> headers,
      int expected) {
    @Override
    public String toString() {
      return controller + " " + method + " " + path;
    }
  }

  static Stream<Call> representatives() {
    return Stream.of(
        new Call("ConfigController", "GET", "/api/v1/config", null, Map.of(), 200),
        new Call("MemoryApiController", "GET", "/api/v1/memories/types", null, Map.of(), 200),
        new Call(
            "AttachmentController",
            "GET",
            "/api/v1/attachments?userId=auth-u",
            null,
            Map.of(),
            200),
        new Call(
            "AuditController",
            "GET",
            "/api/v1/audit/since?tenantId=default&subjectId=auth-u&at=2026-01-01T00:00:00Z",
            null,
            Map.of(),
            200),
        new Call(
            "DreamingController",
            "GET",
            "/api/v1/dreaming/proposals?userId=auth-u",
            null,
            Map.of(),
            200),
        new Call("ReviewController", "GET", "/api/v1/review?userId=auth-u", null, Map.of(), 200),
        new Call("RecordController", "GET", "/api/v1/records?userId=auth-u", null, Map.of(), 200),
        // 409 is this server's served answer when it keeps no journal (RecordController#journal);
        // what matters here is that the token gets past the filter, and the 401 cases above.
        new Call("RecordController", "GET", "/api/v1/journal?userId=auth-u", null, Map.of(), 409),
        new Call(
            "SessionController",
            "POST",
            "/api/v1/sessions/auth-s/messages",
            Map.of("userId", "auth-u", "role", "user", "content", "hello"),
            Map.of(),
            201),
        new Call(
            "ForgetController",
            "POST",
            "/api/v1/memories/forget/preview",
            Map.of("userId", "auth-u", "type", "episodic"),
            Map.of(),
            200),
        new Call(
            "EventController",
            "POST",
            "/api/v1/events",
            Map.of(
                "userId", "auth-u",
                "source", "ci",
                "subject", "issue-1",
                "predicate", "status",
                "reason", "corrected",
                "authority", "PIPELINE",
                "reference", "PR #1"),
            Map.of(),
            200),
        new Call(
            "ErasureController",
            "POST",
            "/api/v1/admin/erasure",
            Map.of(
                "tenantId", "default",
                "subjectId", "auth-u",
                "requestId", "DSAR-1",
                "issuedBy", "dpo",
                "confirmSegment", "default/auth-u",
                "dryRun", true),
            Map.of("X-Erasure-Credential", "correct-horse"),
            200));
  }

  @LocalServerPort int port;

  @Value("${memory.server.token}")
  String token;

  @AfterAll
  static void close() {
    HTTP.close();
  }

  HttpResponse<String> send(Call call, String authorization) throws Exception {
    var builder =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + call.path()))
            .timeout(Duration.ofSeconds(30));
    call.headers().forEach(builder::header);
    if (authorization != null) {
      builder.header("Authorization", authorization);
    }
    if (call.body() == null) {
      builder.method(call.method(), HttpRequest.BodyPublishers.noBody());
    } else {
      builder
          .header("Content-Type", "application/json")
          .method(
              call.method(),
              HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(call.body())));
    }
    return HTTP.send(builder.build(), HttpResponse.BodyHandlers.ofString());
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("representatives")
  void refusedWithoutTheToken(Call call) throws Exception {
    var response = send(call, null);
    assertThat(response.statusCode()).isEqualTo(401);
    assertThat(response.body()).isEmpty();
    assertThat(response.headers().firstValue("WWW-Authenticate")).contains("Bearer");
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("representatives")
  void refusedWithAWrongToken(Call call) throws Exception {
    var wrong = "Bearer " + token.substring(0, token.length() - 1) + "Z";
    for (var authorization :
        List.of(wrong, "Bearer " + token + "x", "Basic " + token, token, "Bearer ")) {
      var response = send(call, authorization);
      assertThat(response.statusCode()).as(authorization).isEqualTo(401);
      assertThat(response.body()).as(authorization).isEmpty();
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("representatives")
  void servedWithTheRightToken(Call call) throws Exception {
    var response = send(call, "Bearer " + token);
    assertThat(response.statusCode()).as(response.body()).isEqualTo(call.expected());
  }

  @Test
  void readinessAndHealthStayOpenAndSayNothingElse() throws Exception {
    // The probes answer UP and nothing else: no component, no detail. The root also lists the names
    // of its two probe groups, which are Boot's fixed names and say nothing about this server.
    var expected =
        Map.of(
            "/actuator/health/readiness", List.of("status"),
            "/actuator/health/liveness", List.of("status"),
            "/actuator/health", List.of("groups", "status"));
    for (var probe : expected.entrySet()) {
      var path = probe.getKey();
      var response =
          HTTP.send(
              HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET().build(),
              HttpResponse.BodyHandlers.ofString());
      assertThat(response.statusCode()).as(path).isEqualTo(200);
      var body = JSON.readTree(response.body());
      assertThat(body.propertyNames())
          .as(path)
          .containsExactlyInAnyOrderElementsOf(probe.getValue());
      assertThat(body.get("status").asString()).as(path).isEqualTo("UP");
    }
  }

  @Test
  void everythingElseOutsideTheApiNeedsTheTokenToo() throws Exception {
    for (var path : List.of("/actuator", "/error", "/", "/api", "/nope")) {
      var response =
          HTTP.send(
              HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET().build(),
              HttpResponse.BodyHandlers.ofString());
      assertThat(response.statusCode()).as(path).isEqualTo(401);
    }
  }

  @Test
  void anEncodedPathCannotSlipPastTheCheck() throws Exception {
    for (var path :
        List.of(
            "/%61pi/v1/config",
            "/api/v1/%63onfig",
            "/actuator/health/../../api/v1/config",
            "/actuator/health/%2e%2e/%2e%2e/api/v1/config",
            "/actuator/health;x=/../../api/v1/config",
            "//api/v1/config")) {
      var response =
          HTTP.send(
              HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET().build(),
              HttpResponse.BodyHandlers.ofString());
      assertThat(response.statusCode()).as(path).isIn(400, 401, 404);
      assertThat(response.body()).as(path).doesNotContain("\"retrieval\"");
    }
  }

  @Test
  void configReportsTheBindAndTheModeButNeverTheToken() throws Exception {
    var response =
        send(
            new Call("ConfigController", "GET", "/api/v1/config", null, Map.of(), 200),
            "Bearer " + token);
    var data = JSON.readTree(response.body()).get("data");
    assertThat(data.get("auth").asString()).isEqualTo("token");
    assertThat(data.get("authTokenSource").asString()).isEqualTo("memory.server.token");
    assertThat(data.get("authDelegated").asString()).isEqualTo("none");
    assertThat(data.get("bind").asString()).isEqualTo("127.0.0.1");
    assertThat(response.body()).doesNotContain(token);
  }
}
