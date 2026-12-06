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

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import tools.jackson.databind.json.JsonMapper;

/**
 * The default stays what it was (#458 S1, proposal section 3.4 and owner decision D1): with {@code
 * memory.server.auth=token} the one token is a binding with asserted identity, so a request's
 * {@code userId}, {@code agentId} and {@code namespace} name the principal exactly as before, and
 * {@code /api/v1/config} and {@code /api/v1/whoami} say so. A server bound off loopback in this
 * mode warns at every start that identity is asserted.
 */
@ExtendWith(OutputCaptureExtension.class)
class AssertedIdentityHttpTest {

  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final HttpClient HTTP =
      HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
  private static final String TOKEN = "memory-server-test-token-0123456789abcdef";
  private static final String WARNING = "identity is asserted";

  @TempDir Path temp;

  private static HttpResponse<String> send(
      ConfigurableApplicationContext app, String method, String path, Object body)
      throws Exception {
    var port = ((WebServerApplicationContext) app).getWebServer().getPort();
    var builder =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .header("Authorization", "Bearer " + TOKEN)
            .timeout(Duration.ofSeconds(60));
    if (body == null) {
      builder.method(method, HttpRequest.BodyPublishers.noBody());
    } else {
      builder
          .header("Content-Type", "application/json")
          .method(method, HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
    }
    return HTTP.send(builder.build(), HttpResponse.BodyHandlers.ofString());
  }

  @Test
  void tokenModeKeepsAssertedIdentityAndSaysSo(CapturedOutput output) throws Exception {
    try (var app =
        CredentialIdentityHttpTest.boot("--memory.server.data-dir=" + temp.resolve("data"))) {
      var config = JSON.readTree(send(app, "GET", "/api/v1/config", null).body()).path("data");
      assertThat(config.path("auth").asString()).isEqualTo("token");
      assertThat(config.path("identity").asString()).isEqualTo("asserted");
      assertThat(config.path("identityPrincipalsFile").asString()).isEqualTo("none");
      assertThat(config.path("callerPrincipal").asString()).isEqualTo("asserted");

      var whoami = send(app, "GET", "/api/v1/whoami", null);
      assertThat(whoami.statusCode()).as(whoami.body()).isEqualTo(200);
      var me = JSON.readTree(whoami.body()).path("data");
      assertThat(me.path("identity").asString()).isEqualTo("asserted");
      assertThat(me.path("tenants").toString()).isEqualTo("[\"*\"]");

      // A legacy client's flow, unchanged: whoever the request names, in whichever namespace.
      for (var user : new String[] {"alice", "bob"}) {
        var stored =
            send(
                app,
                "POST",
                "/api/v1/memories",
                Map.of(
                    "userId", user,
                    "namespace", "acme",
                    "agentId", user + "-assistant",
                    "memoryType", "semantic",
                    "source", "slack",
                    "authority", "VERIFIER",
                    "text", user + " keeps a note."));
        assertThat(stored.statusCode()).as(stored.body()).isEqualTo(201);
      }
      var defaulted =
          send(
              app,
              "POST",
              "/api/v1/memories",
              Map.of(
                  "userId", "carol", "memoryType", "semantic", "authority", "HUMAN", "text", "x"));
      assertThat(JSON.readTree(defaulted.body()).path("data").path("namespace").asString())
          .isEqualTo("default");
    }
    assertThat(output.getAll()).as("loopback: no warning").doesNotContain(WARNING);
  }

  @Test
  void tokenModeOffLoopbackWarnsAtEveryStart(CapturedOutput output) throws Exception {
    for (var start = 1; start <= 2; start++) {
      try (var app =
          CredentialIdentityHttpTest.boot(
              "--memory.server.data-dir=" + temp.resolve("data"), "--server.address=0.0.0.0")) {
        assertThat(count(output.getAll(), WARNING)).as("start " + start).isEqualTo(start);
      }
    }
  }

  private static int count(String log, String marker) {
    var n = 0;
    for (var i = log.indexOf(marker); i >= 0; i = log.indexOf(marker, i + 1)) {
      n++;
    }
    return n;
  }
}
