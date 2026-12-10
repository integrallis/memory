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
import java.util.List;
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
  private final AtomicReference<String> lastPath = new AtomicReference<>();
  private final AtomicReference<String> lastBody = new AtomicReference<>();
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
          lastBody.set(
              new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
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

  /** What a default memory-server reports for each policy the embedded variables describe. */
  private static final String DEFAULT_POLICIES =
      "{\"success\":true,\"data\":{\"build\":\"0.0.1\",\"persistence\":\"off\","
          + "\"admissionPolicy\":\"default: admit=ALL supersede=ALL\","
          + "\"admissionPolicyOverrides\":\"0\","
          + "\"isolationPolicy\":\"requireAgent=false requireSession=false agentPrivate=false"
          + " grants=none\","
          + "\"taskOutcomeGate\":\"false\",\"erasure\":\"disabled\","
          + "\"erasureAuthority\":\"none (every call refused)\"}}";

  /**
   * Every embedded policy variable, with a value that describes the default server's policy and one
   * that does not. A variable added to {@link EmbeddedBackend#policyVariables()} without a row here
   * fails {@link #everyPolicyVariableIsCheckedAgainstTheServer()}.
   */
  private static final java.util.Map<String, java.util.List<String>> MATCHING_AND_NOT =
      java.util.Map.ofEntries(
          java.util.Map.entry("MEMORY_ADMISSION_MAY_ADMIT", java.util.List.of("all", "HUMAN")),
          java.util.Map.entry("MEMORY_ADMISSION_MAY_SUPERSEDE", java.util.List.of("ALL", "NONE")),
          java.util.Map.entry(
              "MEMORY_ADMISSION_SCOPE_POLICIES", java.util.List.of("", "acme/jordan=HUMAN/HUMAN")),
          java.util.Map.entry("MEMORY_ISOLATION_REQUIRE_AGENT", java.util.List.of("false", "true")),
          java.util.Map.entry(
              "MEMORY_ISOLATION_REQUIRE_SESSION", java.util.List.of("false", "true")),
          java.util.Map.entry("MEMORY_ISOLATION_AGENT_PRIVATE", java.util.List.of("", "true")),
          java.util.Map.entry("MEMORY_ISOLATION_GRANTS", java.util.List.of("", "coder>planner:1")),
          java.util.Map.entry("MEMORY_TASKS_OUTCOME_GATE", java.util.List.of("false", "true")),
          java.util.Map.entry("MEMORY_ERASURE_ENABLED", java.util.List.of("false", "true")),
          java.util.Map.entry(
              "MEMORY_ERASURE_SHARED_SECRET", java.util.List.of("", "not-printed-s3cret")));

  /**
   * #242, owner decision (option C): with {@code --server}, every embedded policy variable set in
   * the shell is compared with the server's {@code /api/v1/config}. One that describes the server's
   * policy passes silently, so a shell running both keeps working; one that does not is a usage
   * error naming the variable. No variable is skipped: each has a value of each kind here.
   */
  @Test
  void everyPolicyVariableIsCheckedAgainstTheServer() {
    assertThat(MATCHING_AND_NOT.keySet())
        .containsExactlyInAnyOrderElementsOf(EmbeddedBackend.policyVariables().keySet());
    body = DEFAULT_POLICIES;
    for (var entry : MATCHING_AND_NOT.entrySet()) {
      var name = entry.getKey();
      var matching =
          CliRun.in(
              home,
              java.util.Map.of(name, entry.getValue().get(0)),
              "--server",
              url(),
              "config",
              "-o",
              "json");
      assertThat(matching.exit()).as(name + " matching the server").isEqualTo(ExitCode.OK.code());
      assertThat(matching.err()).as(name + " matching the server").doesNotContain(name);

      var mismatched =
          CliRun.in(
              home,
              java.util.Map.of(name, entry.getValue().get(1)),
              "--server",
              url(),
              "config",
              "-o",
              "json");
      assertThat(mismatched.exit())
          .as(name + " contradicting the server")
          .isEqualTo(ExitCode.USAGE.code());
      assertThat(mismatched.err()).as(name + " contradicting the server").contains(name);
      assertThat(mismatched.err()).doesNotContain("not-printed-s3cret");
    }
  }

  /** A refused invocation stops before the command: a write reaches no server. */
  @Test
  void aContradictedVariableStopsAWriteBeforeItIsSent() {
    body = DEFAULT_POLICIES;
    var run =
        CliRun.in(
            home,
            java.util.Map.of("MEMORY_ISOLATION_REQUIRE_AGENT", "true"),
            "--server",
            url(),
            "remember",
            "Jordan prefers email.",
            "-o",
            "json");
    assertThat(run.exit()).isEqualTo(ExitCode.USAGE.code());
    assertThat(lastPath.get()).isEqualTo("/api/v1/config");
  }

  /**
   * A server whose {@code /api/v1/config} does not report the policy a variable describes cannot
   * confirm it: refused, not assumed to match.
   */
  @Test
  void aPolicyTheServerDoesNotReportIsRefused() {
    var run =
        CliRun.in(
            home,
            java.util.Map.of("MEMORY_ISOLATION_REQUIRE_AGENT", "false"),
            "--server",
            url(),
            "config",
            "-o",
            "json");
    assertThat(run.exit()).isEqualTo(ExitCode.USAGE.code());
    assertThat(run.err()).contains("MEMORY_ISOLATION_REQUIRE_AGENT").contains("isolationPolicy");
  }

  @Test
  void noPolicyVariableMeansNoCheck() {
    var run = CliRun.in(home, java.util.Map.of(), "--server", url(), "config", "-o", "json");
    assertThat(run.exit()).isEqualTo(ExitCode.OK.code());
    assertThat(run.err()).doesNotContain("MEMORY_");
  }

  private static String isolationReport(String grants) {
    return "{\"success\":true,\"data\":{\"build\":\"0.0.1\",\"persistence\":\"off\","
        + "\"isolationPolicy\":\"requireAgent=false requireSession=false agentPrivate=true"
        + " grants="
        + grants
        + "\"}}";
  }

  private CliRun config(String name, String value) {
    return CliRun.in(
        home, java.util.Map.of(name, value), "--server", url(), "config", "-o", "json");
  }

  /** #507 review follow-up 1: an agent id may hold a space; grants are the rest of the report. */
  @Test
  void grantsAreComparedWholeEvenWhenAnAgentIdHasASpace() {
    body = isolationReport("planner bot>coder:1");
    assertThat(config("MEMORY_ISOLATION_GRANTS", "planner bot>coder:1").exit())
        .isEqualTo(ExitCode.OK.code());
    var other = config("MEMORY_ISOLATION_GRANTS", "planner x>coder:1");
    assertThat(other.exit()).isEqualTo(ExitCode.USAGE.code());
    assertThat(other.err()).contains("planner bot>coder:1");
  }

  /** #507 review follow-up 3: the same grant named twice is one grant, as a set. */
  @Test
  void aGrantNamedTwiceIsOneGrant() {
    body = isolationReport("coder>planner:1");
    assertThat(config("MEMORY_ISOLATION_GRANTS", "coder>planner:1,coder>planner:1").exit())
        .isEqualTo(ExitCode.OK.code());
  }

  /**
   * #507 review follow-up 2: the boolean spellings memory-server's configuration accepts for the
   * same variable (Spring's: true/false, on/off, yes/no, 1/0, any case) mean the same here.
   */
  @Test
  void theBooleanSpellingsTheServerAcceptsAreAccepted() {
    body = isolationReport("none");
    for (var yes : java.util.List.of("true", "ON", "yes", "1")) {
      assertThat(config("MEMORY_ISOLATION_AGENT_PRIVATE", yes).exit())
          .as(yes)
          .isEqualTo(ExitCode.OK.code());
    }
    for (var no : java.util.List.of("false", "off", "No", "0")) {
      var run = config("MEMORY_ISOLATION_AGENT_PRIVATE", no);
      assertThat(run.exit()).as(no).isEqualTo(ExitCode.USAGE.code());
      assertThat(run.err()).as(no).contains("agentPrivate=true");
    }
    var nonsense = config("MEMORY_ISOLATION_AGENT_PRIVATE", "maybe");
    assertThat(nonsense.exit()).isEqualTo(ExitCode.USAGE.code());
    assertThat(nonsense.err()).contains("must be");
  }

  /**
   * #507 review follow-up 4: the refusal names a way out that works. Every command is refused while
   * the variable is set, `memory config` included, so it says how to run without it.
   */
  @Test
  void theRefusalSaysHowToRunWithoutTheVariable() {
    body = isolationReport("none");
    var run = config("MEMORY_ISOLATION_AGENT_PRIVATE", "false");
    assertThat(run.err()).contains("env -u MEMORY_ISOLATION_AGENT_PRIVATE");
  }

  /**
   * #626 item 6: {@code MEMORY_RERANK_MODEL} and {@code MEMORY_RERANK_OVERFETCH} are expectations
   * of the server in remote mode, checked against its {@code rerankModel} and {@code
   * rerankOverFetch} as the other retrieval settings are. A hosted model is compared by the vendor
   * id the server reports for it.
   */
  @Test
  void theRerankModelAndOverFetchAreCheckedAgainstTheServer() {
    body =
        "{\"success\":true,\"data\":{\"rerank\":\"true\","
            + "\"rerankModel\":\"gpt-4o-mini-2024-07-18\",\"rerankOverFetch\":\"4\"}}";
    var matching =
        CliRun.in(
            home,
            Map.of(
                "MEMORY_RERANK_MODEL", "openai:gpt-4o-mini-2024-07-18",
                "MEMORY_RERANK_OVERFETCH", "4"),
            "--server",
            url(),
            "config");
    assertThat(matching.exit()).as(matching.err()).isZero();

    var overFetch =
        CliRun.in(home, Map.of("MEMORY_RERANK_OVERFETCH", "3"), "--server", url(), "config");
    assertThat(overFetch.exit()).isEqualTo(2);
    assertThat(overFetch.err())
        .contains("rerank.over-fetch=3")
        .contains("rerankOverFetch '4'")
        .contains("unset MEMORY_RERANK_OVERFETCH");

    var model =
        CliRun.in(
            home,
            Map.of("MEMORY_RERANK_MODEL", "modeljars:org.example:other:1.0"),
            "--server",
            url(),
            "config");
    assertThat(model.exit()).isEqualTo(2);
    assertThat(model.err())
        .contains("rerank.model=modeljars:org.example:other:1.0")
        .contains("rerankModel 'gpt-4o-mini-2024-07-18'");
  }

  /**
   * Review of #671: a server whose reranker is off reports {@code rerankOverFetch} blank and
   * applies none, so an over-fetch given in this shell is not compared there, and no command,
   * {@code config} included, is refused over it.
   */
  @Test
  void anOverFetchIsNotComparedWithAServerWhoseRerankerIsOff() {
    body =
        "{\"success\":true,\"data\":{\"rerank\":\"false\","
            + "\"rerankModel\":\"modeljars:org.example:m:1\",\"rerankOverFetch\":\"\"}}";
    var config =
        CliRun.in(home, Map.of("MEMORY_RERANK_OVERFETCH", "5"), "--server", url(), "config");
    assertThat(config.exit()).as(config.err()).isZero();

    // Left out, with rerank reported off, is still a server that applies none: not compared.
    body =
        "{\"success\":true,\"data\":{\"rerank\":\"false\","
            + "\"rerankModel\":\"modeljars:org.example:m:1\"}}";
    var missing =
        CliRun.in(home, Map.of("MEMORY_RERANK_OVERFETCH", "5"), "--server", url(), "config");
    assertThat(missing.exit()).as(missing.err()).isZero();
  }

  /**
   * #682: a server that reports its reranker on, or does not report whether it is on, but leaves
   * out {@code rerankOverFetch} cannot confirm an over-fetch given in this shell, so the setting is
   * refused as any other key the server leaves out is, not skipped.
   */
  @Test
  void anOverFetchTheServerLeavesOutIsRefusedUnlessItsRerankerIsOff() {
    for (var data :
        List.of(
            "{\"rerank\":\"true\",\"rerankModel\":\"modeljars:org.example:m:1\"}",
            "{\"rerankModel\":\"modeljars:org.example:m:1\"}")) {
      body = "{\"success\":true,\"data\":" + data + "}";
      var run =
          CliRun.in(home, Map.of("MEMORY_RERANK_OVERFETCH", "5"), "--server", url(), "config");
      assertThat(run.exit()).as(data + ": " + run.err()).isEqualTo(ExitCode.USAGE.code());
      assertThat(run.err())
          .as(data)
          .contains("rerank.over-fetch=5")
          .contains(
              "cannot be confirmed: the server's /api/v1/config does not report"
                  + " rerankOverFetch");
    }
  }

  /**
   * #626 item 3: a refused retrieval setting set by more than one source is only cleared by
   * removing it from all of them, so the remedy names every source, not only the one that won. Here
   * the flag, the variable and a profile all set {@code retrieval.fusion}.
   */
  @Test
  void theRetrievalRefusalNamesEverySourceThatSetsTheKey() {
    assertThat(
            CliRun.in(home, Map.of(), "--fusion", "additive", "profile", "create", "fused").exit())
        .isZero();
    body = "{\"success\":true,\"data\":{\"fusion\":\"RRF\"}}";

    var run =
        CliRun.in(
            home,
            Map.of("MEMORY_RETRIEVAL_FUSION", "additive"),
            "--server",
            url(),
            "--profile",
            "fused",
            "--fusion",
            "additive",
            "config");

    assertThat(run.exit()).as(run.err()).isEqualTo(2);
    assertThat(run.err())
        .contains("drop --fusion from the command line")
        .contains("unset MEMORY_RETRIEVAL_FUSION")
        .contains("env -u MEMORY_RETRIEVAL_FUSION")
        .contains("take retrieval.fusion out of profile fused");

    // A key set by one source alone names that source only.
    var flagOnly = CliRun.in(home, "--server", url(), "--fusion", "additive", "config");
    assertThat(flagOnly.exit()).isEqualTo(2);
    assertThat(flagOnly.err())
        .contains("drop --fusion from the command line")
        .doesNotContain("unset MEMORY_RETRIEVAL_FUSION")
        .doesNotContain("out of profile");
  }

  /**
   * #507 review B3, owner decision: since #504 the server reports the default write policy and how
   * many segments override it ({@code admissionPolicyOverrides}), never which. The scope policies'
   * count is compared exactly; when it matches, a one-line notice says the per-scope contents
   * cannot be verified remotely, so the variable never passes silently.
   */
  @Test
  void scopePoliciesAreComparedByCountWithANoticeThatTheirContentsAreNotVerified() {
    body =
        "{\"success\":true,\"data\":{\"build\":\"0.0.1\",\"persistence\":\"off\","
            + "\"admissionPolicy\":\"default: admit=ALL supersede=ALL\","
            + "\"admissionPolicyOverrides\":\"1\"}}";
    var matching = config("MEMORY_ADMISSION_SCOPE_POLICIES", "acme/jordan=HUMAN/HUMAN");
    assertThat(matching.exit()).isEqualTo(ExitCode.OK.code());
    assertThat(matching.err())
        .contains("MEMORY_ADMISSION_SCOPE_POLICIES")
        .contains("cannot be verified remotely");
    assertThat(matching.err().lines().filter(l -> l.contains("cannot be verified")).count())
        .isEqualTo(1);

    var miscounted =
        config("MEMORY_ADMISSION_SCOPE_POLICIES", "acme/jordan=HUMAN/HUMAN;acme/sam=HUMAN/HUMAN");
    assertThat(miscounted.exit()).isEqualTo(ExitCode.USAGE.code());
    assertThat(miscounted.err()).contains("MEMORY_ADMISSION_SCOPE_POLICIES").contains("1");
  }

  /**
   * {@code memory sync} in remote mode (#15): the directory's projection files go to the server as
   * {@code files}, and the server's answer is written back over the directory, a file it no longer
   * returns removed.
   */
  @Test
  void syncSendsTheDirectoryAndWritesTheAnswerBackOverIt() throws Exception {
    var dir = home.resolve(".memory");
    java.nio.file.Files.createDirectories(dir.resolve("history"));
    java.nio.file.Files.writeString(dir.resolve("index.md"), "old index");
    java.nio.file.Files.writeString(dir.resolve("gone.md"), "edited by hand");
    body =
        "{\"success\":true,\"data\":{\"changes\":[{\"path\":\"gone.md\",\"recordId\":\"gone\","
            + "\"kind\":\"RETRACTED\",\"detail\":\"retired as RETRACTED\"}],"
            + "\"files\":{\"index.md\":\"new index\",\"history/gone.md\":\"closed\"}}}";

    var run = CliRun.in(home, "--server", url(), "sync", dir.toString(), "-o", "json");

    assertThat(run.exit()).as(run.err()).isZero();
    assertThat(lastPath.get()).isEqualTo("/api/v1/projection/sync");
    assertThat(lastBody.get()).contains("\"gone.md\":\"edited by hand\"").contains("\"userId\"");
    assertThat(run.json().get("counts").get("RETRACTED").asInt()).isEqualTo(1);
    assertThat(java.nio.file.Files.readString(dir.resolve("index.md"))).isEqualTo("new index");
    assertThat(java.nio.file.Files.readString(dir.resolve("history/gone.md"))).isEqualTo("closed");
    assertThat(dir.resolve("gone.md")).doesNotExist();
  }

  /**
   * #623: the server reads the index it is sent as the evidence of a deletion, so a remote sync
   * sends only the index lines naming a file this machine's last sync wrote ({@code
   * .~memory-rendered}); a committed or forged line stays on disk but is not sent. The answer is
   * recorded as the new state.
   */
  @Test
  void syncSendsOnlyTheIndexLinesThisMachinesLastSyncWrote() throws Exception {
    var dir = home.resolve(".memory");
    java.nio.file.Files.createDirectories(dir.resolve("history"));
    var index = "---\nmemory.projection: 1\n---\n- [a](a.md) - mine\n- [b](b.md) - committed\n";
    java.nio.file.Files.writeString(dir.resolve("index.md"), index);
    java.nio.file.Files.writeString(
        dir.resolve(".~memory-rendered"), "# state\ndirectory: " + dir.toRealPath() + "\na.md\n");
    body =
        "{\"success\":true,\"data\":{\"changes\":[],"
            + "\"files\":{\"index.md\":\"new index\",\"c.md\":\"rendered\"}}}";

    var run = CliRun.in(home, "--server", url(), "sync", dir.toString(), "-o", "json");

    assertThat(run.exit()).as(run.err()).isZero();
    assertThat(lastBody.get()).contains("- [a](a.md) - mine").doesNotContain("(b.md)");
    assertThat(java.nio.file.Files.readString(dir.resolve(".~memory-rendered")))
        .contains("c.md")
        .doesNotContain("a.md")
        .doesNotContain("index.md");
  }

  /**
   * Review of #650: after checking out an older commit, the ignored state still lists b but the
   * committed index no longer does; no line naming b is sent, so b is not retracted.
   */
  @Test
  void aFileTheCheckedOutIndexNoLongerListsIsNotSent() throws Exception {
    var dir = home.resolve(".memory");
    java.nio.file.Files.createDirectories(dir.resolve("history"));
    java.nio.file.Files.writeString(
        dir.resolve("index.md"), "---\nmemory.projection: 1\n---\n- [a](a.md) - older commit\n");
    java.nio.file.Files.writeString(
        dir.resolve(".~memory-rendered"),
        "# state\ndirectory: " + dir.toRealPath() + "\na.md\nb.md\n");
    body = "{\"success\":true,\"data\":{\"changes\":[],\"files\":{\"index.md\":\"x\"}}}";

    var run = CliRun.in(home, "--server", url(), "sync", dir.toString(), "-o", "json");

    assertThat(run.exit()).as(run.err()).isZero();
    assertThat(lastBody.get()).contains("- [a](a.md) - older commit").doesNotContain("b.md");
  }

  /** #623: a state file written for another directory is ignored, as a missing one is. */
  @Test
  void aStateFileForAnotherDirectoryIsIgnored() throws Exception {
    var dir = home.resolve(".memory");
    java.nio.file.Files.createDirectories(dir.resolve("history"));
    java.nio.file.Files.writeString(
        dir.resolve("index.md"), "---\nmemory.projection: 1\n---\n- [a](a.md) - mine\n");
    java.nio.file.Files.writeString(
        dir.resolve(".~memory-rendered"), "# state\ndirectory: /elsewhere/.memory\na.md\n");
    body = "{\"success\":true,\"data\":{\"changes\":[],\"files\":{\"index.md\":\"x\"}}}";

    var run = CliRun.in(home, "--server", url(), "sync", dir.toString(), "-o", "json");

    assertThat(run.exit()).as(run.err()).isZero();
    assertThat(lastBody.get()).doesNotContain("(a.md)");
  }

  /** #623: --allow-mass-retract sends the confirmation; without it the field is absent. */
  @Test
  void allowMassRetractSendsTheConfirmationField() throws Exception {
    var dir = home.resolve(".memory");
    java.nio.file.Files.createDirectories(dir);
    body = "{\"success\":true,\"data\":{\"changes\":[],\"files\":{}}}";

    var plain = CliRun.in(home, "--server", url(), "sync", dir.toString(), "-o", "json");
    assertThat(plain.exit()).as(plain.err()).isZero();
    assertThat(lastBody.get()).doesNotContain("allowMassRetract");

    var confirmed =
        CliRun.in(
            home, "--server", url(), "sync", dir.toString(), "--allow-mass-retract", "-o", "json");
    assertThat(confirmed.exit()).as(confirmed.err()).isZero();
    assertThat(lastBody.get()).contains("\"allowMassRetract\":true");
  }

  /** #623: a fresh clone has no local state, so no index line naming a record file is sent. */
  @Test
  void aFreshCloneSendsNoIndexLineAndSoCountsNoDeletion() throws Exception {
    var dir = home.resolve(".memory");
    java.nio.file.Files.createDirectories(dir.resolve("history"));
    java.nio.file.Files.writeString(
        dir.resolve("index.md"), "---\nmemory.projection: 1\n---\n- [a](a.md) - committed\n");
    body = "{\"success\":true,\"data\":{\"changes\":[],\"files\":{\"index.md\":\"x\"}}}";

    var run = CliRun.in(home, "--server", url(), "sync", dir.toString(), "-o", "json");

    assertThat(run.exit()).as(run.err()).isZero();
    assertThat(lastBody.get()).contains("memory.projection: 1").doesNotContain("(a.md)");
  }

  @Test
  void syncAgainstAServerWithTheWritePathOffIsAConflictAndChangesNothing() throws Exception {
    var dir = home.resolve(".memory");
    java.nio.file.Files.createDirectories(dir);
    java.nio.file.Files.writeString(dir.resolve("note.md"), "kept");
    status = 409;
    body =
        "{\"success\":false,\"error\":\"projection write-back is disabled"
            + " (memory.server.projection.write-back=false)\"}";

    var run = CliRun.in(home, "--server", url(), "sync", dir.toString());

    assertThat(run.exit()).isEqualTo(ExitCode.CONFLICT.code());
    assertThat(run.err()).contains("memory.server.projection.write-back");
    assertThat(java.nio.file.Files.readString(dir.resolve("note.md"))).isEqualTo("kept");
  }
}
