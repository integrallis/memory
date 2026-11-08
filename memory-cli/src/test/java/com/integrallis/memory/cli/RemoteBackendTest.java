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
import java.nio.file.Path;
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
  private final AtomicReference<String> lastPath = new AtomicReference<>();
  private volatile int status = 200;
  private volatile String body =
      "{\"success\":true,\"data\":{\"build\":\"0.0.1\",\"persistence\":\"off\"}}";

  @BeforeEach
  void start() throws Exception {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/api/v1/",
        exchange -> {
          lastQuery.set(exchange.getRequestURI().getRawQuery());
          lastPath.set(exchange.getRequestURI().getRawPath());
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

  @Test
  void aResponseThatIsNotTheEnvelopeIsAnError() {
    body = "<html>proxy login</html>";
    var run = CliRun.in(home, "--server", url(), "config");
    assertThat(run.exit()).isEqualTo(ExitCode.ERROR.code());
    assertThat(run.err()).contains("not a memory-server response");
  }

  /** #187 readiness: the token from MEMORY_TOKEN goes out as a bearer token on every request. */
  @Test
  void theTokenFromTheEnvironmentIsSentAsABearerToken() {
    var run =
        CliRun.in(home, java.util.Map.of("MEMORY_TOKEN", "s3cret"), "--server", url(), "config");
    assertThat(run.exit()).isZero();
    assertThat(lastAuthorization.get()).isEqualTo("Bearer s3cret");
  }

  @Test
  void theTokenFileInTheHomeIsUsedWhenTheVariableIsNot() throws Exception {
    java.nio.file.Files.writeString(home.resolve("token"), "from-file\n");
    assertThat(CliRun.in(home, "--server", url(), "config").exit()).isZero();
    assertThat(lastAuthorization.get()).isEqualTo("Bearer from-file");

    var run =
        CliRun.in(home, java.util.Map.of("MEMORY_TOKEN", "from-env"), "--server", url(), "config");
    assertThat(run.exit()).isZero();
    assertThat(lastAuthorization.get()).isEqualTo("Bearer from-env");
  }

  @Test
  void withoutATokenNoAuthorizationIsSent() {
    assertThat(CliRun.in(home, "--server", url(), "config").exit()).isZero();
    assertThat(lastAuthorization.get()).isNull();
  }

  private static final String TOKEN = "cli-test-token-0123456789abcdef0123456789";

  @Test
  void theTokenIsReadFromMemoryTokenFileAheadOfTheHomeFiles() throws Exception {
    java.nio.file.Files.writeString(home.resolve("token"), "from-home\n");
    var file = java.nio.file.Files.writeString(home.resolve("server-token"), TOKEN + "\n");
    var run =
        CliRun.in(
            home,
            java.util.Map.of("MEMORY_TOKEN_FILE", file.toString()),
            "--server",
            url(),
            "config");
    assertThat(run.exit()).isZero();
    assertThat(lastAuthorization.get()).isEqualTo("Bearer " + TOKEN);
  }

  @Test
  void theServersDefaultFileUnderTheUserHomeIsTheLastPlaceLooked() throws Exception {
    // CliRun's MEMORY_HOME and user home are both `home`, so $MEMORY_HOME/token is home/token and
    // ~/.memory/token is home/.memory/token: a server run by this user without a data directory.
    java.nio.file.Files.createDirectories(home.resolve(".memory"));
    java.nio.file.Files.writeString(home.resolve(".memory").resolve("token"), TOKEN);
    assertThat(CliRun.in(home, "--server", url(), "config").exit()).isZero();
    assertThat(lastAuthorization.get()).isEqualTo("Bearer " + TOKEN);

    java.nio.file.Files.writeString(home.resolve("token"), "from-home\n");
    assertThat(CliRun.in(home, "--server", url(), "config").exit()).isZero();
    assertThat(lastAuthorization.get()).isEqualTo("Bearer from-home");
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
        CliRun.in(
            home,
            java.util.Map.of("MEMORY_TOKEN", TOKEN),
            "--server",
            url(),
            "config",
            "-o",
            "json");
    assertThat(wrong.exit()).isEqualTo(ExitCode.ERROR.code());
    assertThat(wrong.errorJson().get("message").asString())
        .contains("from env MEMORY_TOKEN")
        .doesNotContain(TOKEN);
    assertThat(wrong.out() + wrong.err()).doesNotContain(TOKEN);
  }

  @Test
  void aMissingNamedTokenFileOrAnEmptyFoundOneIsAnError() throws Exception {
    var absent =
        CliRun.in(
            home,
            java.util.Map.of("MEMORY_TOKEN_FILE", home.resolve("absent").toString()),
            "--server",
            url(),
            "config");
    assertThat(absent.exit()).isEqualTo(ExitCode.ERROR.code());
    assertThat(absent.err()).contains("cannot read the token file");

    java.nio.file.Files.writeString(home.resolve("token"), "\n");
    var empty = CliRun.in(home, "--server", url(), "config");
    assertThat(empty.exit()).isEqualTo(ExitCode.ERROR.code());
    assertThat(empty.err()).contains("is empty");
  }

  /** #178: reads by id name the user, the tenant and the agent, as the server requires. */
  @Test
  void aReadByIdNamesThePrincipal() {
    body = "{\"success\":false,\"error\":\"Memory not found\"}";
    status = 404;
    var run =
        CliRun.in(
            home,
            "--server",
            url(),
            "--tenant",
            "acme",
            "--agent",
            "planner",
            "get",
            "mem-1",
            "-o",
            "json");
    assertThat(run.exit()).isEqualTo(ExitCode.NOT_FOUND.code());
    assertThat(lastPath.get()).isEqualTo("/api/v1/records/mem-1");
    assertThat(lastQuery.get()).isEqualTo("userId=jordan&namespace=acme&agentId=planner");
  }

  /** A server that keeps no journal answers 409; that is "no journal", an error, not a conflict. */
  @Test
  void aServerWithoutAJournalIsAnErrorNotAConflict() {
    body = "{\"success\":false,\"error\":\"no readable journal\"}";
    status = 409;
    var run = CliRun.in(home, "--server", url(), "log", "-o", "json");
    assertThat(run.exit()).isEqualTo(ExitCode.ERROR.code());
    assertThat(run.errorJson().get("message").asString()).contains("no readable journal");
  }

  /**
   * The embedded store's policy variables configure a store this process opens; against a server
   * they configure nothing, since the server applies its own policy. Named on stderr rather than
   * ignored silently, so a caller who set one does not believe it took effect, and not refused,
   * because memory-server reads the same names and a shell running both is normal (#242).
   */
  @Test
  void anEmbeddedPolicyVariableIsNamedAsIgnoredAgainstAServer() {
    // #242: the server reads the same variable names, so a shell running both must keep working;
    // the variable is not applied remotely, and the CLI now says so instead of staying silent.
    var run =
        CliRun.in(
            home,
            java.util.Map.of("MEMORY_ISOLATION_REQUIRE_AGENT", "true"),
            "--server",
            url(),
            "config",
            "-o",
            "json");
    assertThat(run.exit()).isEqualTo(ExitCode.OK.code());
    assertThat(run.err())
        .contains("MEMORY_ISOLATION_REQUIRE_AGENT")
        .contains("server applies its own policy");
  }

  @Test
  void noPolicyVariableMeansNoWarning() {
    var run = CliRun.in(home, java.util.Map.of(), "--server", url(), "config", "-o", "json");
    assertThat(run.exit()).isEqualTo(ExitCode.OK.code());
    assertThat(run.err()).doesNotContain("server applies its own policy");
  }
}
