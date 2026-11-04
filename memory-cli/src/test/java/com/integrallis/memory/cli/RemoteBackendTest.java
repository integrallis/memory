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
package com.integrallis.memory.cli;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The remote backend's HTTP handling against a stand-in server: what it asks for, and how each
 * status the server can answer becomes an exit code. Parity with the real server is tested in
 * memory-server, which can boot one.
 */
class RemoteBackendTest {

  @TempDir Path home;

  private HttpServer server;
  private final AtomicReference<String> lastQuery = new AtomicReference<>();
  private final AtomicReference<String> lastAuthorization = new AtomicReference<>();
  private volatile int status = 200;
  private volatile String body =
      "{\"success\":true,\"data\":{\"build\":\"0.0.1\",\"persistence\":\"off\"}}";

  @BeforeEach
  void start() throws Exception {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/api/v1/config",
        exchange -> {
          lastQuery.set(exchange.getRequestURI().getRawQuery());
          lastAuthorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
          if (status == 401) {
            // As memory-server answers (#187): the status and nothing else.
            exchange.sendResponseHeaders(401, -1);
            exchange.close();
            return;
          }
          var bytes = body.getBytes(StandardCharsets.UTF_8);
          exchange.getResponseHeaders().add("Content-Type", "application/json");
          exchange.sendResponseHeaders(status, bytes.length);
          try (var out = exchange.getResponseBody()) {
            out.write(bytes);
          }
        });
    server.start();
  }

  @AfterEach
  void stop() {
    server.stop(0);
  }

  private String url() {
    return "http://127.0.0.1:" + server.getAddress().getPort();
  }

  @Test
  void configReportsWhatTheServerSaysAboutItselfForThePrincipalsScope() {
    var run = CliRun.in(home, "--server", url(), "--tenant", "acme", "config", "-o", "json");

    assertThat(run.exit()).isZero();
    var backend = run.json().get("backend");
    assertThat(backend.get("mode").asString()).isEqualTo("remote");
    assertThat(backend.get("location").asString()).isEqualTo(url());
    assertThat(backend.get("reported").get("build").asString()).isEqualTo("0.0.1");
    assertThat(lastQuery.get()).isEqualTo("namespace=acme&userId=jordan");
  }

  @Test
  void aTrailingSlashOnTheServerUrlIsTolerated() {
    assertThat(CliRun.in(home, "--server", url() + "/", "config").exit()).isZero();
  }

  @Test
  void eachServerStatusMapsToItsExitCode() {
    body = "{\"success\":false,\"error\":\"nope\"}";
    for (var mapping : new int[][] {{403, 3}, {404, 6}, {409, 4}, {412, 4}, {400, 1}, {500, 1}}) {
      status = mapping[0];
      var run = CliRun.in(home, "--server", url(), "config", "-o", "json");
      assertThat(run.exit()).as("HTTP " + mapping[0]).isEqualTo(mapping[1]);
      assertThat(run.errorJson().get("message").asString())
          .as("HTTP " + mapping[0])
          .contains(String.valueOf(mapping[0]))
          .contains("nope");
    }
  }

  private static final String TOKEN = "cli-test-token-0123456789abcdef0123456789";

  @Test
  void theTokenFromMemoryTokenIsSentAsABearerCredential() {
    var run = CliRun.in(home, Map.of("MEMORY_TOKEN", TOKEN), "--server", url(), "config");
    assertThat(run.exit()).isZero();
    assertThat(lastAuthorization.get()).isEqualTo("Bearer " + TOKEN);
  }

  @Test
  void theTokenIsReadFromMemoryTokenFile() throws Exception {
    var file = Files.writeString(home.resolve("server-token"), TOKEN + "\n");
    var run =
        CliRun.in(home, Map.of("MEMORY_TOKEN_FILE", file.toString()), "--server", url(), "config");
    assertThat(run.exit()).isZero();
    assertThat(lastAuthorization.get()).isEqualTo("Bearer " + TOKEN);
  }

  @Test
  void theTokenIsReadFromTheServersDefaultFileUnderTheHomeDirectory() throws Exception {
    // CliRun's user home is `home`: a server run by this user without a data directory writes here.
    Files.createDirectories(home.resolve(".memory"));
    Files.writeString(home.resolve(".memory").resolve("token"), TOKEN);
    assertThat(CliRun.in(home, "--server", url(), "config").exit()).isZero();
    assertThat(lastAuthorization.get()).isEqualTo("Bearer " + TOKEN);
  }

  @Test
  void withNoTokenAnywhereNoHeaderIsSent() {
    assertThat(CliRun.in(home, "--server", url(), "config").exit()).isZero();
    assertThat(lastAuthorization.get()).isNull();
  }

  @Test
  void a401SaysTheTokenIsMissingOrWrongAndWhereItLookedWithoutPrintingIt() {
    status = 401;
    var missing = CliRun.in(home, "--server", url(), "config", "-o", "json");
    assertThat(missing.exit()).isEqualTo(ExitCode.ERROR.code());
    assertThat(missing.errorJson().get("message").asString())
        .contains("401")
        .contains("none was found")
        .contains("MEMORY_TOKEN");

    var wrong =
        CliRun.in(home, Map.of("MEMORY_TOKEN", TOKEN), "--server", url(), "config", "-o", "json");
    assertThat(wrong.exit()).isEqualTo(ExitCode.ERROR.code());
    assertThat(wrong.errorJson().get("message").asString())
        .contains("from env MEMORY_TOKEN")
        .doesNotContain(TOKEN);
    assertThat(wrong.out() + wrong.err()).doesNotContain(TOKEN);
  }

  @Test
  void anUnreadableTokenFileIsAnError() {
    var run =
        CliRun.in(
            home,
            Map.of("MEMORY_TOKEN_FILE", home.resolve("absent").toString()),
            "--server",
            url(),
            "config");
    assertThat(run.exit()).isEqualTo(ExitCode.ERROR.code());
    assertThat(run.err()).contains("cannot read the token file");
  }

  @Test
  void aResponseThatIsNotTheEnvelopeIsAnError() {
    body = "<html>proxy login</html>";
    var run = CliRun.in(home, "--server", url(), "config");
    assertThat(run.exit()).isEqualTo(ExitCode.ERROR.code());
    assertThat(run.err()).contains("not a memory-server response");
  }
}
