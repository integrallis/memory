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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Runs one scenario's steps against a {@link RunningServer}.
 *
 * <p>Each step is a map with one kind key (its arguments) and optional {@code expect} and {@code
 * save}. The kinds map one-to-one onto the REST endpoints they name; the endpoints were read in
 * memory-server's controllers, cited beside each below. {@code ${name}} in any string is replaced
 * with a value an earlier step saved; {@code ${scenarioStart}} is the instant the scenario began.
 *
 * <p>{@code server.config} values are compared exactly, or as a prefix when they end in {@code *}.
 *
 * <p>{@code restart} stops and starts the server on the same data directory; {@code append} writes
 * into its files while it is down, and {@code env} changes its environment from that start on, so
 * one scenario can hold a switch's behaviour off and then on over the same data.
 *
 * <p>Expectations: {@code status}; {@code fields} (path to value, {@code <absent>} for a missing
 * field, {@code <present>} for any non-blank value); {@code contains} and {@code excludes}
 * (substrings of the raw body); {@code count} (path to an array's size); {@code atMost} (path to an
 * array's largest allowed size); {@code top} ({@code text} found in the {@code text} or {@code
 * content} of one of the first {@code k} elements of {@code data}); {@code notTop} (the converse);
 * {@code headers} (name to {@code <present>} or a value). A {@code request} or {@code remember}
 * step may send extra request headers ({@code headers: {name: value}}; a remember step's are taken
 * out of its body), and a {@code save} entry may name a response header as {@code header:<Name>}.
 * Paths are dot-separated, with numbers for array indexes: {@code data.0.id}. A {@code save} of an
 * object or array keeps it whole: a string that is exactly {@code ${name}} becomes a copy of it, so
 * a step can send a document back (a recorded recall manifest, #523).
 *
 * <p>The {@code cli} step runs the {@code memory} command line as its own process in remote mode
 * against the server ({@link CliStep}): {@code cli: {args: [...], user: U, tenant: T, env: {...}}}.
 * Its {@code status} is the exit code (expected 0 unless given), its body is the JSON document the
 * command printed ({@code -o json}). {@code ${cliDir}} is an empty directory of the scenario's own,
 * for files a command writes or reads, and {@code ${okfFixtures}} the directory of OKF bundles
 * under {@code src/e2eTest/resources/okf}.
 *
 * <p>The {@code file} step ({@link FileStep}) writes, edits ({@code replace: {from, to}}), deletes
 * or reads a file under {@code ${cliDir}}, as a person or a coding agent edits a projected file
 * between {@code cli} steps; its raw answer is the file's text afterwards.
 *
 * <p>A step with {@code retry: {within: PT90S}} is run again every half second until its
 * expectations hold or the duration runs out, and fails with its last failure then: for a read that
 * waits on background work, such as an erasure's status reaching {@code PURGED} in the background
 * purge pass. Never for a write, which it would repeat.
 *
 * <p>{@code restart} takes {@code append} (text appended to data-directory files while stopped, a
 * torn write) and {@code wipe: true} (the data directory emptied while stopped, a lost disk: the
 * object-store floor's restore, #61).
 *
 * <p>The {@code parallel} step ({@link ParallelStep}) runs its sub-steps at the same time: {@code
 * parallel: {repeat: N, steps: [...]}}, each sub-step an ordinary step with its own {@code expect}
 * and {@code save}, {@code ${i}} in it replaced by 1..N. It fails listing every sub-step that
 * failed. A failing step is a {@link StepFailure} carrying its number, which is what a scenario's
 * {@code expectedToFail} names ({@link ExpectedFailure}).
 *
 * <p>{@code task.begin}, {@code task.note}, {@code task.end} and {@code task.status} drive {@code
 * /api/v1/tasks} ({@link TaskSteps}): {@code taskId} goes into the path, everything else is the
 * body or query as the route takes it; begin and note expect 201 unless told otherwise.
 *
 * <p>{@code corpus} ingests a slice of a published dataset named by its SHA-256 and compares each
 * item's {@code found/evidence} outcome in the top {@code k} with its pin ({@link CorpusStep}); a
 * corpus without a SHA-256 is refused.
 *
 * <p>{@code mcp} stops the server, runs memory-mcp-server over stdio against its data directory,
 * calls one tool with the MCP SDK's client, and starts the server again ({@link McpStep}). Its
 * status is 0 for an answer and 1 for an answer flagged {@code isError}; its body is {@code
 * {isError, text, tools}}.
 *
 * <p>A runner built with {@link #ScenarioRunner(Scenario, RunningServer, ServerClient)} sends every
 * request through that client instead of the server's own, while starts, restarts, the data
 * directory and the {@code server.config} check stay with the server: how {@link BrokenServerTest}
 * runs an unchanged scenario through a {@link FaultProxy} in front of the real server (#186).
 *
 * <p>Credential identity (#458 S1): a scenario's {@code principals} are its actors ({@link
 * Principals}). Any step may carry {@code as: <actor>}, and is then sent with that actor's
 * credential; {@code principals.revoke: {actor: A}} revokes A's entry in the running server's
 * principals file.
 */
final class ScenarioRunner {

  private static final Pattern VARIABLE = Pattern.compile("\\$\\{([A-Za-z0-9_.-]+)}");
  private static final String ABSENT = "<absent>";
  private static final String PRESENT = "<present>";
  private static final Set<String> RESERVED = Set.of("expect", "save", "note", "retry", "as");

  private final Scenario scenario;
  private final RunningServer server;
  private final java.util.function.Supplier<ServerClient> client;
  private final Map<String, String> variables = new ConcurrentHashMap<>();

  /**
   * Saved objects and arrays, substituted as themselves where a string is exactly {@code ${name}}.
   */
  private final Map<String, JsonNode> trees = new ConcurrentHashMap<>();

  ScenarioRunner(Scenario scenario, RunningServer server) {
    this(scenario, server, server::client);
  }

  /**
   * A runner whose requests all go through {@code via}, for example a {@link FaultProxy} in front
   * of {@code server}; the server is still the one started, restarted and configured.
   */
  ScenarioRunner(Scenario scenario, RunningServer server, ServerClient via) {
    this(scenario, server, () -> via);
  }

  private ScenarioRunner(
      Scenario scenario, RunningServer server, java.util.function.Supplier<ServerClient> client) {
    this.scenario = scenario;
    this.server = server;
    this.client = client;
    variables.put("scenarioStart", Instant.now().toString());
    variables.put("dataDir", server.dataDir().toString());
    // The server's token, so a scenario can assert that no answer ever carries it (#187).
    client.get().token().ifPresent(token -> variables.put("token", token));
    variables.put(
        "cliDir",
        server.dataDir().resolveSibling("cli-files-" + server.dataDir().getFileName()).toString());
    variables.put("okfFixtures", okfFixtures());
  }

  /** The OKF bundles on the e2eTest classpath, as a directory. */
  private static String okfFixtures() {
    var url = ScenarioRunner.class.getResource("/okf");
    if (url == null) {
      return "";
    }
    try {
      return java.nio.file.Path.of(url.toURI()).toString();
    } catch (java.net.URISyntaxException e) {
      throw new IllegalStateException(e);
    }
  }

  void run() {
    assertConfig();
    var index = 0;
    for (var step : scenario.steps()) {
      index++;
      var kind = kindOf(step);
      var label = "step " + index + " (" + kind + ")";
      try {
        if (kind.equals("parallel")) {
          System.out.printf("[e2e] %s %s %s%n", scenario.name(), label, step.path(kind));
          var subSteps = ParallelStep.expand(step.path(kind));
          ParallelStep.run(subSteps.stream().<Runnable>map(sub -> () -> runStep(sub)).toList());
        } else {
          System.out.printf(
              "[e2e] %s %s %s%n", scenario.name(), label, substitute(step.path(kind)));
          runStep(step);
        }
      } catch (AssertionError e) {
        throw new StepFailure(
            index, kind, scenario.name() + " " + label + ": " + e.getMessage() + note(step), e);
      }
    }
  }

  /** One step: its request, then its expectations and saves. */
  private void runStep(JsonNode step) {
    var kind = kindOf(step);
    if (kind.equals("parallel")) {
      throw new IllegalArgumentException("a parallel step cannot nest another parallel step");
    }
    var within = retryWithin(step);
    if (within.isPresent()) {
      var last = new java.util.concurrent.atomic.AtomicReference<ServerClient.Response>();
      retrying(
          within.get(),
          RETRY_EVERY,
          () -> {
            var response = execute(kind, substitute(step.path(kind)), clientFor(step));
            if (response != null) {
              check(kind, substitute(step.path("expect")), response);
            }
            last.set(response);
          });
      if (last.get() != null) {
        save(step.path("save"), last.get());
      }
      return;
    }
    var response = execute(kind, substitute(step.path(kind)), clientFor(step));
    if (response != null) {
      check(kind, substitute(step.path("expect")), response);
      save(step.path("save"), response);
    }
  }

  /** How often a {@code retry} step is run again. */
  private static final java.time.Duration RETRY_EVERY = java.time.Duration.ofMillis(500);

  /**
   * A step's {@code retry: {within: <ISO-8601 duration>}}, if it has one: for a read whose
   * expectations wait on background work (an erasure's purge pass), never for a write.
   */
  static java.util.Optional<java.time.Duration> retryWithin(JsonNode step) {
    var within = step.path("retry").path("within");
    return within.isMissingNode() || within.isNull()
        ? java.util.Optional.empty()
        : java.util.Optional.of(java.time.Duration.parse(within.asText()));
  }

  /**
   * Runs {@code attempt} until it completes without an {@link AssertionError}, every {@code every},
   * for at most {@code within}; then rethrows the last failure.
   */
  static void retrying(java.time.Duration within, java.time.Duration every, Runnable attempt) {
    var deadline = System.nanoTime() + within.toNanos();
    while (true) {
      try {
        attempt.run();
        return;
      } catch (AssertionError failed) {
        if (System.nanoTime() >= deadline) {
          throw failed;
        }
        try {
          Thread.sleep(every.toMillis());
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw failed;
        }
      }
    }
  }

  /**
   * One expectation that did not hold: its kind ({@code status}, {@code fields}, {@code top}, ...,
   * or {@code error} when the step could not be checked at all), its statement, which never quotes
   * the response body, and what was found instead when that is response data (a ranking's texts).
   * {@code expectedToFail.failure} is matched against the statement only.
   */
  record Assertion(String kind, String statement, String actual) {

    String describe() {
      return actual.isEmpty() ? statement : statement + ": " + actual;
    }
  }

  /**
   * What one request answered and which of its expectations failed. {@code status} is -1 when there
   * was no answer to check (the request failed, or the step broke before or after it).
   */
  record Outcome(int status, String body, List<Assertion> failed) {

    Outcome {
      failed = List.copyOf(failed);
    }

    /** A step that could not be checked: a harness or transport error, no response. */
    static Outcome error(String message) {
      return new Outcome(-1, "", List.of(new Assertion("error", String.valueOf(message), "")));
    }

    String describe() {
      var parts = new ArrayList<String>();
      failed.forEach(a -> parts.add(a.describe()));
      return (status < 0 ? "no response" : "status " + status) + ": " + String.join("; ", parts);
    }
  }

  /** A checked request whose expectations did not hold, carrying the structured outcome. */
  static final class CheckFailed extends AssertionError {

    private static final long serialVersionUID = 1L;

    private final transient Outcome outcome;

    CheckFailed(Outcome outcome, String message) {
      super(message);
      this.outcome = outcome;
    }

    Outcome outcome() {
      return outcome;
    }
  }

  /**
   * A step that failed: which one (1-based, as the scenario lists them), and the outcome of each
   * request that failed in it (one, or one per failing sub-step of a {@code parallel} step). What
   * {@code expectedToFail} is judged against ({@link ExpectedFailure#judge}).
   */
  static final class StepFailure extends AssertionError {

    private static final long serialVersionUID = 1L;

    private final int step;
    private final String kind;
    private final transient List<Outcome> outcomes;

    /** A failure with no checked response: its outcome is an {@code error}. */
    StepFailure(int step, String kind, String message) {
      super(message);
      this.step = step;
      this.kind = kind;
      this.outcomes = List.of(Outcome.error(message));
    }

    /** A failure whose outcomes are read from its cause. */
    StepFailure(int step, String kind, String message, Throwable cause) {
      super(message, cause);
      this.step = step;
      this.kind = kind;
      this.outcomes = outcomesOf(cause);
    }

    private static List<Outcome> outcomesOf(Throwable cause) {
      if (cause instanceof CheckFailed checked) {
        return List.of(checked.outcome());
      }
      if (cause instanceof ParallelStep.Failed parallel) {
        return parallel.failures().stream().flatMap(t -> outcomesOf(t).stream()).toList();
      }
      return List.of(Outcome.error(String.valueOf(cause)));
    }

    int step() {
      return step;
    }

    String kind() {
      return kind;
    }

    List<Outcome> outcomes() {
      return outcomes;
    }
  }

  private static String note(JsonNode step) {
    var note = step.path("note").asText("");
    return note.isBlank() ? "" : "\n  (" + note + ")";
  }

  /** The scenario's declared /config values, against what the running server reports. */
  void assertConfig() {
    var mismatched = new ArrayList<String>();
    scenario
        .config()
        .forEach(
            (key, expected) -> {
              var actual = server.configValue(key).orElse(ABSENT);
              var wanted = substitute(TextNode.valueOf(expected)).asText();
              var matches =
                  wanted.endsWith("*")
                      ? actual.startsWith(wanted.substring(0, wanted.length() - 1))
                      : actual.equals(wanted);
              if (!matches) {
                mismatched.add(
                    key + ": expected '" + wanted + "', server reports '" + actual + "'");
              }
            });
    if (!mismatched.isEmpty()) {
      throw new AssertionError(
          scenario.name()
              + ": the server is not configured as the scenario claims:\n  "
              + String.join("\n  ", mismatched));
    }
  }

  private static String kindOf(JsonNode step) {
    var kinds = new ArrayList<String>();
    step.fieldNames()
        .forEachRemaining(
            name -> {
              if (!RESERVED.contains(name)) {
                kinds.add(name);
              }
            });
    if (kinds.size() != 1) {
      throw new IllegalArgumentException("a step names exactly one kind, found " + kinds);
    }
    return kinds.getFirst();
  }

  /**
   * The client a step sends with: the server's default, or with {@code as: <actor>} that actor's
   * credential from the scenario's {@code principals} (#458 S1).
   */
  private ServerClient clientFor(JsonNode step) {
    var actor = step.path("as");
    if (actor.isMissingNode() || actor.isNull()) {
      return client.get();
    }
    return client.get().withToken(server.principals().token(actor.asText()));
  }

  private ServerClient.Response execute(String kind, JsonNode args, ServerClient http) {
    return switch (kind) {
      // MemoryApiController.java:160 createMemory. memoryType defaults to semantic here only to
      // keep the scenarios short; the server itself requires it.
      // A remember step's headers (#504 review: X-Trust-Credential) are sent as request headers,
      // never in the body.
      case "remember" ->
          args.has("headers")
              ? http.send(
                  "POST",
                  "/api/v1/memories",
                  rememberBody(args),
                  authorization("token", http),
                  headersOf(args.path("headers")))
              : http.send("POST", "/api/v1/memories", withType(args));
      // MemoryApiController.java:526 searchMemories.
      case "recall" -> http.send("POST", "/api/v1/memories/search", args);
      // MemoryApiController.java:401 getMemory; userId required since #175.
      case "get" ->
          http.send("GET", byId(args) + query(args, "userId", "namespace", "agentId"), null);
      // MemoryApiController.java:436 updateMemory: supersedes, the old version is kept.
      case "update", "supersede" -> http.send("PUT", byId(args), withType(withoutPath(args)));
      // MemoryApiController.java:494 deleteMemory: a RETRACTED claim, history retained.
      case "delete" ->
          http.send("DELETE", byId(args) + query(args, "userId", "namespace", "agentId"), null);
      // AuditController.java:140 since: every version whose transaction time moved at or after
      // `at`, superseded and retracted ones included.
      case "history" ->
          http.send(
              "GET",
              "/api/v1/audit/since"
                  + query(
                      Map.of(
                          "tenantId", args.path("namespace").asText("default"),
                          "subjectId", args.path("userId").asText(),
                          "at", args.path("at").asText(variables.get("scenarioStart")))),
              null);
      // AuditController.java:91 journal: a record's decisions, following supersession forward.
      case "journal" ->
          http.send(
              "GET",
              "/api/v1/audit/journal"
                  + query(
                      Map.of(
                          "tenantId", args.path("namespace").asText("default"),
                          "subjectId", args.path("userId").asText(),
                          "id", args.path("id").asText())),
              null);
      // ReviewController.java:64 list and :83 resolve.
      case "review.list" ->
          http.send(
              "GET",
              "/api/v1/review" + query(args, "userId", "namespace", "agentId", "status"),
              null);
      case "review.resolve" ->
          http.send(
              "POST",
              "/api/v1/review/" + enc(args.path("id").asText()) + "/resolve",
              withoutPath(args));
      // RecordController /records: the segment's versions, or the set as of validAt / knownAt
      // (#193), with no query.
      case "records" ->
          http.send(
              "GET",
              "/api/v1/records"
                  + query(args, "userId", "namespace", "agentId", "since", "validAt", "knownAt"),
              null);
      // ProjectionController (#193): the projection's files, and one file's text. The path is sent
      // as written, so a scenario can name a nested file or a refused one.
      case "projection.list" ->
          http.send(
              "GET", "/api/v1/projection" + query(args, "userId", "namespace", "agentId"), null);
      case "projection.read" ->
          http.send(
              "GET",
              "/api/v1/projection/"
                  + args.path("path").asText()
                  + query(args, "userId", "namespace", "agentId"),
              null);
      // EventController.java:62 apply.
      case "event" -> http.send("POST", "/api/v1/events", args);
      // DreamingController.java:79 run, :137 accept, :166 reject, :123 diff.
      case "dream" ->
          http.send(
              "POST", "/api/v1/dreaming/run" + query(args, "userId", "namespace", "agentId"), null);
      case "proposal.accept", "proposal.reject" ->
          http.send(
              "POST",
              "/api/v1/dreaming/proposals/"
                  + enc(args.path("id").asText())
                  + "/"
                  + kind.substring("proposal.".length())
                  + query(args, "userId", "namespace", "agentId"),
              null);
      case "proposal.diff" ->
          http.send(
              "GET",
              "/api/v1/dreaming/proposals/"
                  + enc(args.path("id").asText())
                  + "/diff"
                  + query(args, "userId", "namespace", "agentId"),
              null);
      // ConfigController.java:169.
      case "config" -> http.get("/api/v1/config");
      // Any route, with the credential a scenario chooses (#187): auth token (the default, the
      // server's own), none (no Authorization header) or wrong (a well-formed bearer value that is
      // not the token). method defaults to GET; body is sent as JSON when given.
      case "request" -> {
        var body = args.get("body");
        yield http.send(
            args.path("method").asText("GET"),
            args.path("path").asText(),
            body == null || body.isNull() ? null : body,
            authorization(args.path("auth").asText("token"), http),
            headersOf(args.path("headers")));
      }
      // Whether anything accepts a connection on the server's port at a local address that is not
      // loopback (#187). Every such address is tried; with none, the scenario is skipped and says
      // so.
      case "probe.offLoopback" -> {
        OffLoopbackProbe.assertNotListening(server.port());
        yield null;
      }
      // restart: {append: {memories.log: "..."}} appends each text, as UTF-8 with no newline, to
      // that file of the data directory while the server is down: a write a crash cut short.
      // restart: {env: {NAME: value}} changes the server's environment for this and every later
      // start (${dataDir} expanded, an empty value unsets): an operator turning a switch on or off
      // over the same data. server.config is still asserted after the start, so a scenario that
      // changes a reported key asserts it in a later config step instead.
      // restart: {wipe: true} first deletes everything in the data directory, as a lost disk or a
      // fresh machine leaves it (#61); the server's token is regenerated and read again.
      case "restart" -> {
        var env = new java.util.LinkedHashMap<String, String>();
        args.path("env").properties().forEach(e -> env.put(e.getKey(), e.getValue().asText()));
        server.restart(
            dir -> {
              if (args.path("wipe").asBoolean(false)) {
                wipeWhileStopped(dir);
              }
              appendWhileStopped(dir, args.path("append"));
            },
            env);
        assertConfig();
        yield null;
      }
      // The command line in remote mode, as its own process (CliStep): export, import, forget and
      // erase reach the server the way a user at a shell reaches it.
      case "cli" ->
          new CliStep(
                  E2eSettings.cliLauncher(),
                  http.base(),
                  http.token(),
                  server.dataDir().resolveSibling("cli-home-" + server.dataDir().getFileName()))
              .run(args);
      // A file under ${cliDir} written, edited, deleted or read between cli steps (FileStep): the
      // edit a person or a coding agent makes to a projected file before `memory sync` (#15).
      case "file" -> new FileStep(java.nio.file.Path.of(variables.get("cliDir"))).run(args);
      case "longmemeval" -> {
        new LongMemEvalSample(args, http).run();
        yield null;
      }
      // TaskController.java:159-235, through TaskSteps: task scopes for coding agents (#292).
      case "task.begin", "task.note", "task.end", "task.status" -> {
        var request = TaskSteps.request(kind, args);
        yield http.send(request.method(), request.path(), request.body());
      }
      // A published, SHA-256-pinned dataset slice with pinned per-item outcomes (CorpusStep).
      case "corpus" -> {
        new CorpusStep(args, http, E2eSettings.datasetCache()).run();
        yield null;
      }
      // memory-mcp-server over stdio against the stopped server's data directory (McpStep); the
      // server is started again on the same directory and environment afterwards.
      case "mcp" -> {
        if (args.path("via").asText("").equals("http")) {
          // The running server's own MCP endpoint (#46): no restart, the step's credential.
          yield McpStep.overHttp(args, http);
        }
        var answer = new ServerClient.Response[1];
        var step =
            args.path("via").asText("").equals("cli")
                ? new McpStep(E2eSettings.cliLauncher(), true)
                : new McpStep(E2eSettings.mcpLauncher());
        server.restart(dir -> answer[0] = step.run(args, dir));
        assertConfig();
        yield answer[0];
      }
      // principals.revoke: {actor: A} rewrites the principals file with A's entry revoked while the
      // server runs, as an operator revoking a credential does (#458 S1); no restart.
      case "principals.revoke" -> {
        server.principals().revoke(args.path("actor").asText());
        server.writePrincipals();
        yield null;
      }
      default -> throw new IllegalArgumentException("unknown step kind '" + kind + "'");
    };
  }

  /**
   * The value a {@code save} entry names: {@code header:<Name>} is that response header, anything
   * else a path into the body.
   */
  static JsonNode saved(String spec, ServerClient.Response response) {
    if (spec.startsWith("header:")) {
      return response
          .headers()
          .firstValue(spec.substring("header:".length()))
          .<JsonNode>map(TextNode::valueOf)
          .orElse(com.fasterxml.jackson.databind.node.MissingNode.getInstance());
    }
    return at(response.body(), spec);
  }

  /** A {@code request} step's extra request headers ({@code headers: {name: value}}). */
  static Map<String, String> headersOf(JsonNode headers) {
    var out = new java.util.LinkedHashMap<String, String>();
    headers.properties().forEach(e -> out.put(e.getKey(), e.getValue().asText()));
    return out;
  }

  private static java.util.Optional<String> authorization(String auth, ServerClient http) {
    return switch (auth) {
      case "token" -> http.token().map(t -> "Bearer " + t);
      case "none" -> java.util.Optional.empty();
      case "wrong" -> java.util.Optional.of("Bearer not-the-server-token-0123456789abcdef");
      default ->
          throw new IllegalArgumentException("auth is token, none or wrong; not '" + auth + "'");
    };
  }

  private static String byId(JsonNode args) {
    return "/api/v1/memories/"
        + enc(args.path("type").asText("semantic"))
        + "/"
        + enc(args.path("id").asText());
  }

  private static JsonNode withType(JsonNode args) {
    var copy = ((ObjectNode) args).deepCopy();
    if (!copy.has("memoryType")) {
      copy.put("memoryType", args.path("type").asText("semantic"));
    }
    copy.remove("type");
    return copy;
  }

  /** A remember step's body: its arguments without {@code headers}, typed as remember sends. */
  static JsonNode rememberBody(JsonNode args) {
    var copy = (ObjectNode) withType(args);
    copy.remove("headers");
    return copy;
  }

  private static JsonNode withoutPath(JsonNode args) {
    var copy = ((ObjectNode) args).deepCopy();
    copy.remove("id");
    return copy;
  }

  /** Sends identity aliases verbatim on partition routes, including conflicting values. */
  static String query(JsonNode args, String... names) {
    var selected = new java.util.LinkedHashSet<>(List.of(names));
    if (selected.contains("userId")) {
      selected.add("scope");
      selected.add("actingFor");
    }
    var params = new java.util.LinkedHashMap<String, String>();
    for (var name : selected) {
      var value = args.get(name);
      if (value != null && !value.isNull()) {
        params.put(name, value.asText());
      }
    }
    return query(params);
  }

  private static String query(Map<String, String> params) {
    var parts = new ArrayList<String>();
    params.forEach((key, value) -> parts.add(enc(key) + "=" + enc(value)));
    return parts.isEmpty() ? "" : "?" + String.join("&", parts);
  }

  private static String enc(String value) {
    return URLEncoder.encode(value, StandardCharsets.UTF_8);
  }

  private void check(String kind, JsonNode expect, ServerClient.Response response) {
    var failures = new ArrayList<Assertion>();
    var status =
        expect
            .path("status")
            .asInt(
                kind.equals("remember")
                    ? 201
                    : kind.equals("cli") || kind.equals("mcp") || kind.equals("file")
                        ? 0
                        : kind.startsWith("task.") ? TaskSteps.defaultStatus(kind) : 200);
    if (response.status() != status) {
      failures.add(
          new Assertion("status", "status " + response.status() + ", expected " + status, ""));
    }
    expect
        .path("fields")
        .properties()
        .forEach(
            e -> {
              var actual = at(response.body(), e.getKey());
              var shown = actual.isMissingNode() || actual.isNull() ? ABSENT : actual.asText();
              var wanted = e.getValue().asText();
              if (wanted.equals(PRESENT)
                  ? shown.equals(ABSENT) || shown.isBlank()
                  : !shown.equals(wanted)) {
                failures.add(
                    new Assertion(
                        "fields",
                        e.getKey() + " = '" + shown + "', expected '" + e.getValue().asText() + "'",
                        ""));
              }
            });
    expect
        .path("contains")
        .forEach(
            text -> {
              if (!response.raw().contains(text.asText())) {
                failures.add(
                    new Assertion("contains", "body does not contain '" + text.asText() + "'", ""));
              }
            });
    expect
        .path("excludes")
        .forEach(
            text -> {
              if (response.raw().contains(text.asText())) {
                failures.add(
                    new Assertion("excludes", "body contains '" + text.asText() + "'", ""));
              }
            });
    expect
        .path("count")
        .properties()
        .forEach(
            e -> {
              var size = at(response.body(), e.getKey()).size();
              if (size != e.getValue().asInt()) {
                failures.add(
                    new Assertion(
                        "count",
                        e.getKey() + " has " + size + " elements, expected " + e.getValue(),
                        ""));
              }
            });
    expect
        .path("atMost")
        .properties()
        .forEach(
            e -> {
              var size = at(response.body(), e.getKey()).size();
              if (size > e.getValue().asInt()) {
                failures.add(
                    new Assertion(
                        "atMost",
                        e.getKey() + " has " + size + " elements, expected at most " + e.getValue(),
                        ""));
              }
            });
    checkTop(expect.path("top"), response, true, failures);
    checkTop(expect.path("notTop"), response, false, failures);
    expect
        .path("headers")
        .properties()
        .forEach(
            e -> {
              var actual = response.headers().firstValue(e.getKey());
              var wanted = e.getValue().asText();
              if (wanted.equals(PRESENT)
                  ? actual.isEmpty()
                  : !actual.orElse(ABSENT).equals(wanted)) {
                failures.add(
                    new Assertion(
                        "headers",
                        "header "
                            + e.getKey()
                            + " = "
                            + actual.orElse(ABSENT)
                            + ", expected "
                            + wanted,
                        ""));
              }
            });
    if (!failures.isEmpty()) {
      var described = new ArrayList<String>();
      failures.forEach(a -> described.add(a.describe()));
      throw new CheckFailed(
          new Outcome(response.status(), response.raw(), failures),
          String.join("; ", described)
              + "\n  response "
              + response.status()
              + ": "
              + abbreviate(response.raw()));
    }
  }

  /** {@code text} is (or is not) in the text of one of the first {@code k} results. */
  private static void checkTop(
      JsonNode spec, ServerClient.Response response, boolean wanted, List<Assertion> failures) {
    if (spec.isMissingNode()) {
      return;
    }
    var k = spec.path("k").asInt(1);
    var text = spec.path("text").asText();
    var results = at(response.body(), spec.path("in").asText("data"));
    var rank = -1;
    for (var i = 0; i < Math.min(k, results.size()); i++) {
      var hit = results.get(i);
      var content = hit.path("text").asText(hit.path("content").asText(""));
      if (content.contains(text)) {
        rank = i + 1;
        break;
      }
    }
    if (wanted && rank < 0) {
      failures.add(
          new Assertion("top", "'" + text + "' is not in the top " + k, texts(results).toString()));
    } else if (!wanted && rank > 0) {
      failures.add(
          new Assertion(
              "notTop",
              "'" + text + "' is at rank " + rank + ", expected outside the top " + k,
              ""));
    }
  }

  private static List<String> texts(JsonNode results) {
    var out = new ArrayList<String>();
    results.forEach(hit -> out.add(hit.path("text").asText(hit.path("content").asText(""))));
    return out;
  }

  private void save(JsonNode save, ServerClient.Response response) {
    save.properties()
        .forEach(
            e -> {
              var value = saved(e.getValue().asText(), response);
              if (value.isMissingNode() || value.isNull()) {
                var statement =
                    "cannot save " + e.getKey() + ": " + e.getValue().asText() + " is absent";
                throw new CheckFailed(
                    new Outcome(
                        response.status(),
                        response.raw(),
                        List.of(new Assertion("save", statement, ""))),
                    statement + " in " + abbreviate(response.raw()));
              }
              if (value.isContainerNode()) {
                trees.put(e.getKey(), value.deepCopy());
                variables.put(e.getKey(), value.toString());
              } else {
                trees.remove(e.getKey());
                variables.put(e.getKey(), value.asText());
              }
            });
  }

  /** Deletes everything under {@code dir}, keeping the directory itself. */
  private static void wipeWhileStopped(java.nio.file.Path dir) {
    try (var paths = java.nio.file.Files.walk(dir)) {
      for (var path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
        if (!path.equals(dir)) {
          java.nio.file.Files.delete(path);
        }
      }
    } catch (java.io.IOException e) {
      throw new java.io.UncheckedIOException("cannot wipe " + dir, e);
    }
  }

  private static void appendWhileStopped(java.nio.file.Path dir, JsonNode files) {
    files
        .properties()
        .forEach(
            e -> {
              try {
                java.nio.file.Files.writeString(
                    dir.resolve(e.getKey()),
                    e.getValue().asText(),
                    StandardCharsets.UTF_8,
                    java.nio.file.StandardOpenOption.CREATE,
                    java.nio.file.StandardOpenOption.APPEND);
              } catch (java.io.IOException failed) {
                throw new java.io.UncheckedIOException(failed);
              }
            });
  }

  /**
   * A dot path into a JSON tree; numeric segments index arrays. A key that itself contains dots,
   * such as {@code /config}'s {@code recovery.memories.tornBytesDropped}, is matched whole when the
   * object has it: {@code data.recovery.memories.tornBytesDropped}.
   */
  static JsonNode at(JsonNode root, String path) {
    var node = root;
    var segments = path.split("\\.");
    for (var i = 0; i < segments.length; i++) {
      var segment = segments[i];
      if (segment.isEmpty()) {
        continue;
      }
      var rest = String.join(".", java.util.Arrays.asList(segments).subList(i, segments.length));
      if (node.isObject() && node.has(rest)) {
        return node.get(rest);
      }
      node =
          node.isArray() && segment.chars().allMatch(Character::isDigit)
              ? node.path(Integer.parseInt(segment))
              : node.path(segment);
    }
    return node;
  }

  /** Replaces {@code ${name}} in every string of a tree with a saved value. */
  private JsonNode substitute(JsonNode node) {
    return substitute(node, variables, trees);
  }

  /**
   * Replaces {@code ${name}} in every string of {@code node} with the value saved under that name.
   * A string that is exactly {@code ${name}}, naming a saved object or array, becomes a copy of
   * that object or array, so a step can send back a JSON document an earlier response returned (a
   * recorded recall manifest, #523); anywhere else a saved tree is substituted as its JSON text.
   */
  static JsonNode substitute(
      JsonNode node, Map<String, String> variables, Map<String, JsonNode> trees) {
    if (node.isTextual()) {
      var whole = VARIABLE.matcher(node.asText());
      if (whole.matches() && trees.containsKey(whole.group(1))) {
        return trees.get(whole.group(1)).deepCopy();
      }
      var matcher = VARIABLE.matcher(node.asText());
      var out = new StringBuilder();
      while (matcher.find()) {
        var value = variables.get(matcher.group(1));
        if (value == null) {
          throw new IllegalArgumentException(
              "${" + matcher.group(1) + "} was never saved; saved so far: " + variables.keySet());
        }
        matcher.appendReplacement(out, Matcher.quoteReplacement(value));
      }
      matcher.appendTail(out);
      return TextNode.valueOf(out.toString());
    }
    if (node.isObject()) {
      var copy = JsonNodeFactory.instance.objectNode();
      node.properties()
          .forEach(e -> copy.set(e.getKey(), substitute(e.getValue(), variables, trees)));
      return copy;
    }
    if (node.isArray()) {
      var copy = JsonNodeFactory.instance.arrayNode();
      node.forEach(each -> copy.add(substitute(each, variables, trees)));
      return copy;
    }
    return node;
  }

  private static String abbreviate(String text) {
    return text.length() <= 1500 ? text : text.substring(0, 1500) + "...";
  }
}
