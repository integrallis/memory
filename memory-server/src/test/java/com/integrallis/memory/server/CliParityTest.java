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

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.cli.CliEnvironment;
import com.integrallis.memory.cli.EmbedderSource;
import com.integrallis.memory.cli.MemoryCli;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * #128 C0 parity gate: every command the CLI's parser defines is run against an embedded store and
 * against this server, booted on a real port, and must exit with the same code and write documents
 * of the same shape. A command added without a case here fails {@link #everyCommandHasACase()}.
 *
 * <p>C1's memory verbs run against the same policy in both modes: the server is booted with an
 * admission journal, agent-private isolation and a write policy admitting only HUMAN and AGENT, and
 * the embedded store is given the same through the environment variables the server's own
 * configuration reads. The embedded side embeds with this server's embedder bean, the stub every
 * HTTP test here uses, so both modes rank the same. A case may name {@code {id}} and {@code {hash}},
 * the last memory a command in that mode wrote, and {@code {t}}, the instant of the last {@code
 * @mark} step.
 *
 * <p>Shapes are compared, not values: the two modes report different locations by design. Ranked
 * answers are the exception, compared line for line by value as well (see {@link #ranking}), so a
 * remote-only reordering fails here. Each store breaks equal scores by its own record IDs, so the
 * comparison finds ties itself and compares a tied run as a multiset, printing each one it relaxes
 * ("parity tie relaxed"); the fixtures are chosen not to tie. Two maps are open by design and compared by presence only:
 * {@code backend.reported}, where the server reports far more than an embedded store can (both
 * must report {@code build} and {@code persistence}), and a profile's {@code settings}, which hold
 * whichever backend was named. YAML is the JSON document re-serialized by the same code, so the
 * cases use JSON and NDJSON.
 */
// The projection's write path is on (#15), so `memory sync` reaches the same route a server
// operator turns on; with it off the remote mode answers 4 by design (ProjectionSyncOffHttpTest).
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = "memory.server.projection.write-back=true")
@ActiveProfiles("test")
class CliParityTest {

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
  private static final Set<String> OPEN_MAPS = Set.of("backend.reported", "items[].settings");
  private static final Pattern VARIABLE = Pattern.compile("\\{(\\w+)}");
  private static final String MARK = "@mark";

  /** The embedded store's policy, the same the server is booted with below. */
  private static final Map<String, String> STORE_POLICY =
      Map.of(
          "MEMORY_ISOLATION_AGENT_PRIVATE", "true",
          "MEMORY_ADMISSION_MAY_ADMIT", "HUMAN,AGENT");

  @DynamicPropertySource
  static void serverPolicy(DynamicPropertyRegistry registry) throws IOException {
    var journal = Files.createTempDirectory("cli-parity-").resolve("journal.ndjson");
    journal.toFile().deleteOnExit();
    journal.getParent().toFile().deleteOnExit();
    registry.add("memory.server.audit.journal", journal::toString);
    registry.add("memory.server.isolation.agent-private", () -> "true");
    registry.add("memory.server.admission.policy.may-admit", () -> "HUMAN,AGENT");
    // No memory.server.index here, on purpose: parity runs on the server's default route
    // (`vectors`) against the embedded store's exact scan. It was pinned to `brute` until #200,
    // because the vectors binding reported scores on the engine's (1 + cos) / 2 scale and the
    // stub's orthogonal vectors cleared the similarity floor the exact scan drops them at.
    // IndexRouteParityTest holds every route to the exact scan's answers.
  }

  /**
   * The parity cases, keyed by the command they exercise. Each runs, in order, in a fresh home per
   * mode, after the mode's backend flag.
   */
  private static final Map<String, List<List<String>>> CASES = cases();

  @LocalServerPort int port;

  @org.springframework.beans.factory.annotation.Value("${memory.server.token}")
  String token;

  @Autowired Embedder embedder;

  @TempDir Path temp;

  private Path embeddedHome;
  private Path remoteHome;

  private record Run(int exit, String out, String err) {}

  @BeforeEach
  void homes() throws Exception {
    embeddedHome = Files.createDirectories(temp.resolve("embedded-home"));
    remoteHome = Files.createDirectories(temp.resolve("remote-home"));
  }

  private static Map<String, List<List<String>>> cases() {
    var cases = new LinkedHashMap<String, List<List<String>>>();
    cases.put("memory", List.of(List.of(), List.of("-o", "json")));
    cases.put("memory hook", List.of(List.of("hook", "-o", "json")));
    cases.put(
        "memory hook capture",
        List.of(List.of("hook", "capture", "Build using Java 25.", "-o", "json")));
    cases.put(
        "memory hook context",
        List.of(
            // Its own word: every case shares one store per mode, and a second "cafe" record
            // would tie with the recall case's below, which each store breaks by its own IDs.
            List.of("remember", "The shop closes at eight.", "-o", "json"),
            List.of("hook", "context", "shop", "--max-chars", "100", "-o", "json"),
            List.of("hook", "context", "shop", "--max-chars", "29", "-o", "json")));

    cases.put(
        "memory remember",
        List.of(
            // Not "Leeds": the toy embedder puts that text on the recall case's "cafe" axis, where
            // its semantic-only rank would tie in fusion with the best keyword match.
            List.of("remember", "The office is in Hull.", "-o", "json"),
            List.of("remember", "The office is in Hull.", "-o", "json"),
            List.of(
                "remember",
                "Jordan lives in York.",
                "--subject",
                "jordan",
                "--predicate",
                "lives-in",
                "--valid-from",
                "2020-01-01",
                "-t",
                "episodic",
                "-o",
                "json"),
            List.of("remember", "A line of its own.", "-o", "ndjson"),
            List.of("remember", "From a hook.", "--authority", "HOOK", "-o", "json"),
            List.of("remember", "x", "--authority", "ROOT", "-o", "json"),
            List.of("remember", "x", "--subject", "s", "-o", "json"),
            List.of("remember", "x", "-t", "no-such-type", "-o", "json")));
    cases.put(
        "memory recall",
        List.of(
            List.of("remember", "The cafe opens at nine.", "-o", "json"),
            // A second, better keyword match, so every recall below ranks two results by distinct
            // scores and the comparison holds their order, ranks and scores line for line.
            List.of("remember", "The cafe sells cafe au lait.", "-o", "json"),
            List.of(MARK),
            List.of("recall", "cafe", "-o", "json"),
            List.of("recall", "cafe", "-o", "ndjson"),
            List.of("recall", "cafe", "--context-chars", "100", "-o", "json"),
            List.of("recall", "cafe", "--context-chars", "100", "-o", "ndjson"),
            List.of("recall", "cafe", "-k", "1", "-t", "semantic", "-o", "json"),
            List.of("recall", "cafe", "--as-of", "2019-01-01", "-o", "json"),
            List.of("recall", "cafe", "--known-at", "{t}", "-o", "json"),
            List.of("recall", "cafe", "--touch", "-o", "json"),
            List.of("recall", "cafe", "--explain", "-o", "json"),
            List.of("recall", "cafe", "--explain", "-o", "ndjson"),
            List.of("recall", "cafe", "-k", "0", "-o", "json")));
    cases.put(
        "memory get",
        List.of(
            // Not "by the window": the toy embedder put that text on the blame case's "ship"
            // axis beside "A line of its own.", a tie on every signal that each store broke by ID.
            List.of("remember", "The desk is by the door.", "-o", "json"),
            List.of("get", "{id}", "-o", "json"),
            List.of("get", "{id}", "-o", "ndjson"),
            List.of("get", "{id}", "--as-of", "2000-01-01", "-o", "json"),
            List.of("get", "mem-missing", "-o", "json"),
            List.of("get", "{id}", "--known-at", "never", "-o", "json")));
    cases.put(
        "memory list",
        List.of(
            List.of("list", "-o", "json"),
            List.of("list", "--all", "-o", "ndjson"),
            List.of("list", "--current", "-t", "episodic", "-o", "json"),
            List.of("list", "--since", "2999-01-01", "-o", "json"),
            List.of("list", "--all", "--current", "-o", "json")));
    cases.put(
        "memory update",
        List.of(
            List.of("remember", "The meeting is on Monday.", "-o", "json"),
            List.of(MARK),
            List.of("update", "{id}", "--text", "Moved.", "--if-match", "beef", "-o", "json"),
            List.of(
                "update",
                "{id}",
                "--text",
                "The meeting is on Tuesday.",
                "--if-match",
                "{hash}",
                "-o",
                "json"),
            List.of("get", "{id}", "--as-of", "{t}", "-o", "json"),
            List.of("update", "{id}", "--text", "By a hook.", "--authority", "HOOK", "-o", "json"),
            List.of("update", "mem-missing", "--text", "x", "-o", "json")));
    cases.put(
        "memory retract",
        List.of(
            List.of("remember", "The printer is broken.", "-o", "json"),
            List.of("retract", "{id}", "--if-match", "beef", "-o", "json"),
            List.of("retract", "{id}", "--if-match", "{hash}", "-o", "json"),
            List.of("retract", "mem-missing", "-o", "json")));
    cases.put(
        "memory history",
        List.of(
            List.of("remember", "The car is blue.", "-o", "json"),
            List.of("update", "{id}", "--text", "The car is red.", "-o", "json"),
            List.of("history", "{id}", "-o", "json"),
            List.of("history", "{id}", "-o", "ndjson"),
            List.of("history", "mem-missing", "-o", "json")));
    cases.put(
        "memory log",
        List.of(
            List.of("log", "-o", "json"),
            List.of("log", "--outcome", "ADMITTED", "-o", "ndjson"),
            List.of("log", "--since", "2999-01-01", "-o", "json"),
            List.of("log", "--outcome", "bogus", "-o", "json")));
    cases.put(
        "memory blame",
        List.of(
            List.of("--agent", "planner", "remember", "Planner: ship Friday.", "-o", "json"),
            List.of("--agent", "planner", "blame", "{id}", "-o", "json"),
            List.of("--agent", "coder", "blame", "{id}", "-o", "json"),
            List.of("--agent", "coder", "get", "{id}", "-o", "json"),
            List.of("--agent", "coder", "history", "{id}", "-o", "json"),
            List.of("--agent", "coder", "update", "{id}", "--text", "Coder.", "-o", "json"),
            List.of("--agent", "coder", "retract", "{id}", "-o", "json"),
            List.of("--agent", "coder", "recall", "ship", "-o", "json"),
            List.of("--agent", "coder", "recall", "ship", "--explain", "-o", "json"),
            List.of("blame", "mem-missing", "-o", "json")));
    // Task scopes (#292). {task} is the last task a command in that mode opened.
    cases.put("memory task", List.of(List.of("task", "-o", "json")));
    cases.put(
        "memory task begin",
        List.of(
            List.of("task", "begin", "-o", "json"),
            List.of("task", "begin", "--context", "office", "--context-limit", "3", "-o", "json"),
            List.of("task", "begin", "--parent", "{task}", "-o", "json"),
            List.of("task", "begin", "--parent", "task-missing", "-o", "json"),
            List.of("task", "begin", "--on-unsettled", "promote", "-o", "ndjson"),
            List.of("task", "begin", "--on-unsettled", "sometimes", "-o", "json"),
            List.of("task", "begin", "--context-limit", "0", "-o", "json")));
    cases.put(
        "memory task note",
        List.of(
            List.of("task", "begin", "-o", "json"),
            List.of("task", "note", "{task}", "The VPN needs MFA.", "-o", "json"),
            List.of(
                "task",
                "note",
                "{task}",
                "On Tuesday the VPN failed.",
                "-t",
                "episodic",
                "-o",
                "json"),
            List.of("task", "note", "{task}", "x", "-t", "no-such-type", "-o", "json"),
            List.of("task", "note", "task-missing", "x", "-o", "json"),
            List.of("--agent", "planner", "task", "begin", "-o", "json"),
            List.of("--agent", "coder", "task", "note", "{task}", "Injected.", "-o", "json")));
    cases.put(
        "memory task end",
        List.of(
            List.of("task", "begin", "-o", "json"),
            List.of("task", "note", "{task}", "Builds need JDK 25.", "-o", "json"),
            List.of("task", "end", "{task}", "--outcome", "succeeded", "-o", "json"),
            List.of("task", "end", "{task}", "--outcome", "passed", "-o", "json"),
            List.of(
                "task",
                "end",
                "{task}",
                "--outcome",
                "succeeded",
                "--authority",
                "AGENT",
                "-o",
                "json"),
            List.of("task", "end", "{task}", "--outcome", "failed", "-o", "json"),
            List.of("task", "begin", "-o", "json"),
            List.of("task", "note", "{task}", "Refused for its authority.", "-o", "json"),
            List.of(
                "task",
                "end",
                "{task}",
                "--outcome",
                "succeeded",
                "--authority",
                "VERIFIER",
                "--command",
                "./gradlew test",
                "--exit-code",
                "0",
                "--report-hash",
                "sha256:ab",
                "-o",
                "json"),
            List.of("task", "begin", "-o", "json"),
            List.of("task", "note", "{task}", "Dropped.", "-o", "json"),
            List.of(
                "task",
                "end",
                "{task}",
                "--outcome",
                "failed",
                "--reason",
                "tests red",
                "-o",
                "ndjson"),
            List.of("task", "begin", "-o", "json"),
            List.of("task", "end", "{task}", "-o", "json"),
            List.of("--agent", "planner", "task", "begin", "-o", "json"),
            List.of(
                "--agent", "coder", "task", "end", "{task}", "--outcome", "failed", "-o", "json"),
            List.of("--agent", "planner", "task", "end", "{task}", "-o", "json")));
    cases.put(
        "memory task status",
        List.of(
            List.of("task", "begin", "-o", "json"),
            List.of("task", "note", "{task}", "Builds need JDK 25.", "-o", "json"),
            List.of("task", "status", "{task}", "-o", "json"),
            List.of("task", "begin", "--parent", "{task}", "-o", "json"),
            List.of("task", "status", "{task}", "-o", "ndjson"),
            List.of("task", "end", "{task}", "--outcome", "failed", "-o", "json"),
            List.of("task", "status", "{task}", "-o", "json"),
            List.of("task", "status", "task-missing", "-o", "json"),
            List.of("--agent", "planner", "task", "begin", "-o", "json"),
            List.of("--agent", "coder", "task", "status", "{task}", "-o", "json"),
            List.of("--agent", "planner", "task", "status", "{task}", "-o", "json")));
    cases.put(
        "memory config",
        List.of(
            List.of("config", "-o", "json"),
            List.of("config", "--show-source", "-o", "json"),
            List.of("config", "--local", "--show-source", "-o", "json"),
            // #468: retrieval settings this server matches (its defaults) pass in remote mode and
            // apply in embedded mode, so both report the same shape.
            List.of(
                "--fusion", "rrf", "--intent-gate", "off", "config", "--show-source", "-o", "json"),
            List.of("config", "-o", "ndjson"),
            List.of("config", "--bogus", "-o", "json")));
    cases.put("memory profile", List.of(List.of("profile", "-o", "json")));
    cases.put(
        "memory profile create",
        List.of(
            List.of("--tenant", "acme", "profile", "create", "work", "-o", "json"),
            List.of("--tenant", "acme", "profile", "create", "work", "-o", "json"),
            List.of("profile", "create", "../bad", "-o", "json")));
    cases.put(
        "memory profile use",
        List.of(
            List.of("profile", "use", "work", "-o", "json"),
            List.of("profile", "use", "nope", "-o", "json")));
    cases.put(
        "memory profile list",
        List.of(
            List.of("profile", "list", "-o", "json"), List.of("profile", "list", "-o", "ndjson")));
    cases.put(
        "memory profile show",
        List.of(
            List.of("profile", "show", "-o", "json"),
            List.of("profile", "show", "nope", "-o", "json")));
    cases.put("memory schema", List.of(List.of("schema")));
    cases.put(
        "memory completion",
        List.of(List.of("completion", "bash"), List.of("completion", "fish", "-o", "json")));
    cases.put("memory up", List.of(List.of("up", "--boot-jar", "/nonexistent/server.jar")));
    cases.put("memory down", List.of(List.of("down", "--pid-file", "/tmp/no.pid")));
    cases.put("memory shell", List.of(List.of("shell")));
    // The projection's write surface (#15, #18). {home} is the mode's own home, so each mode syncs
    // its own directory: a first sync renders, a second finds nothing changed, and a directory
    // holding a file a projection does not write is a conflict in both. init touches only files.
    cases.put(
        "memory sync",
        List.of(
            List.of("sync", "{home}/projection", "-o", "json"),
            List.of("sync", "{home}/projection", "-o", "json"),
            List.of("init", "--repo", "{home}/repo", "-o", "json"),
            List.of("sync", "{home}/repo", "-o", "json")));
    cases.put(
        "memory init",
        List.of(
            List.of("init", "--repo", "{home}/repo2", "-o", "json"),
            List.of("init", "--repo", "{home}/repo2", "--dir", "../outside", "-o", "json")));
    // `memory mcp` (#46) serves an embedded store on stdio and is refused against a server, so
    // only what is the same in both modes is compared here: its help, and an unknown option. The
    // serving itself is McpCommandTest (memory-cli) and scenario 192.
    cases.put(
        "memory mcp",
        List.of(List.of("mcp", "--help"), List.of("mcp", "--no-such-option", "-o", "json")));
    // OKF interchange (#19, #20). {home} is the mode's own home, so the two modes export to
    // different directories. The parity server's policy admits only HUMAN and AGENT, so an import
    // is refused in both modes; the round trip itself is CliInterchangeHttpTest.
    cases.put(
        "memory export",
        List.of(
            List.of("export", "--okf", "{home}/okf-export", "-o", "json"),
            List.of("export", "--okf", "{home}/okf-export", "-o", "json")));
    cases.put(
        "memory import",
        List.of(
            List.of("import", "--okf", "{home}/okf-export", "-o", "json"),
            List.of("import", "--okf", "{home}/no-such-bundle", "-o", "json")));
    // Scoped forget (#85). {state} is the state hash of the last dry run in that mode.
    cases.put(
        "memory forget",
        List.of(
            List.of("remember", "On Friday the build broke.", "-t", "episodic", "-o", "json"),
            List.of("forget", "--type", "episodic", "-o", "json"),
            List.of("forget", "-o", "json"),
            List.of("forget", "--type", "episodic", "--apply", "-o", "json"),
            List.of(
                "forget", "--type", "episodic", "--apply", "--expect-state", "beef", "-o", "json"),
            List.of("--agent", "planner", "forget", "--type", "episodic", "-o", "json"),
            List.of(
                "forget",
                "--type",
                "episodic",
                "--apply",
                "--expect-state",
                "{state}",
                "--reason",
                "parity",
                "-o",
                "json")));
    // Erasure is off on the parity server and in the embedded store alike: not found in both.
    cases.put(
        "memory erase",
        List.of(
            List.of(
                "erase",
                "--request-id",
                "dsar-parity",
                "--issued-by",
                "dpo",
                "--confirm-segment",
                "default/jordan",
                "-o",
                "json"),
            List.of("erase", "--request-id", "dsar-parity", "-o", "json"),
            List.of("erase", "--status", "--request-id", "dsar-parity", "-o", "json")));
    // Reads a local floor and never a backend; the usage refusal is the same in both modes and
    // touches nothing on disk (#61).
    cases.put(
        "memory restore-floor",
        List.of(
            List.of("restore-floor", "--bucket-path", "/nonexistent/floor", "--generation", "1")));
    return cases;
  }

  @Test
  void everyCommandHasACase() {
    // The command list comes from the schema, which the CLI generates from its own parser.
    var schema = run(embeddedHome, List.of("schema", "-o", "json"));
    assertThat(schema.exit()).isZero();
    var paths = new ArrayList<String>();
    JSON.readTree(schema.out()).get("commands").forEach(c -> paths.add(c.get("path").asString()));
    assertThat(paths).isNotEmpty();
    assertThat(CASES.keySet()).containsExactlyInAnyOrderElementsOf(paths);
  }

  @Test
  void everyCommandBehavesTheSameEmbeddedAndRemote() throws Exception {
    var store = temp.resolve("store").toString();
    var server = "http://127.0.0.1:" + port;
    var embeddedVariables = new HashMap<String, String>();
    var remoteVariables = new HashMap<String, String>();
    embeddedVariables.put("home", embeddedHome.toString());
    remoteVariables.put("home", remoteHome.toString());
    for (var entry : CASES.entrySet()) {
      var command = entry.getKey();
      for (var args : entry.getValue()) {
        if (args.equals(List.of(MARK))) {
          var at = mark();
          embeddedVariables.put("t", at);
          remoteVariables.put("t", at);
          continue;
        }
        var label = command + " " + args;
        var embeddedArgs = prepend("--store", store, substitute(args, embeddedVariables));
        var remoteArgs = prepend("--server", server, substitute(args, remoteVariables));
        var embedded = run(embeddedHome, embeddedArgs);
        var remote = run(remoteHome, remoteArgs);
        remember(embedded, embeddedVariables);
        remember(remote, remoteVariables);

        assertThat(remote.exit())
            .as(label + " exit; stderr: " + remote.err())
            .isEqualTo(embedded.exit());
        assertSameShape(
            label + " stdout",
            embedded.out(),
            remote.out(),
            explanations(embeddedHome, embeddedArgs),
            explanations(remoteHome, remoteArgs));
        assertSameShape(label + " stderr", embedded.err(), remote.err());
      }
    }
    // Every tie the comparison relaxed, so a fixture that ties is visible, not silently tolerated.
    RELAXED_TIES.forEach(tie -> System.out.println("parity tie relaxed: " + tie));
  }

  /** An instant strictly between what ran before it and what runs after it. */
  private static String mark() throws InterruptedException {
    Thread.sleep(5);
    var at = Instant.now().toString();
    Thread.sleep(5);
    return at;
  }

  private static List<String> substitute(List<String> args, Map<String, String> variables) {
    var out = new ArrayList<String>();
    for (var arg : args) {
      var matcher = VARIABLE.matcher(arg);
      var text = new StringBuilder();
      while (matcher.find()) {
        var value = variables.get(matcher.group(1));
        assertThat(value).as("variable " + matcher.group(1) + " in " + args).isNotNull();
        matcher.appendReplacement(text, java.util.regex.Matcher.quoteReplacement(value));
      }
      matcher.appendTail(text);
      out.add(text.toString());
    }
    return out;
  }

  /** Keeps the id and hash of the memory a write answered with, for later cases to name. */
  private static void remember(Run run, Map<String, String> variables) {
    if (run.exit() != 0
        || !run.out().strip().startsWith("{")
        || run.out().strip().contains("\n{")) {
      return;
    }
    var state = JSON.readTree(run.out()).path("state");
    if (state.isString()) {
      variables.put("state", state.asString());
    }
    var task = JSON.readTree(run.out()).path("task");
    if (task.isObject() && task.has("id")) {
      variables.put("task", task.get("id").asString());
    }
    var memory = JSON.readTree(run.out()).path("memory");
    if (memory.isObject()) {
      variables.put("id", memory.get("id").asString());
      variables.put("hash", memory.get("contentHash").asString());
    }
  }

  /**
   * The C1 bi-temporal case, by value: in both modes, remember, update, then {@code get --as-of} an
   * instant before the update returns the old reading, from the new version's id.
   */
  @Test
  void getAsOfBeforeAnUpdateReturnsTheOldReadingInBothModes() throws Exception {
    for (var mode : modes("bitemporal")) {
      var id = written(run(mode.home(), mode.args("remember", "Standup is at ten.", "-o", "json")));
      var before = mark();
      var updated =
          written(
              run(
                  mode.home(),
                  mode.args("update", id, "--text", "Standup is at eleven.", "-o", "json")));
      var asOf = run(mode.home(), mode.args("get", updated, "--as-of", before, "-o", "json"));
      assertThat(asOf.exit()).as(mode + " " + asOf.err()).isZero();
      assertThat(JSON.readTree(asOf.out()).get("content").asString())
          .as(mode.toString())
          .isEqualTo("Standup is at ten.");
      var now = run(mode.home(), mode.args("get", updated, "-o", "json"));
      assertThat(JSON.readTree(now.out()).get("content").asString())
          .isEqualTo("Standup is at eleven.");
    }
  }

  /**
   * #193, by value: a claim is keyed the same way in both modes (the subject by {@code
   * ClaimSubject.key}, the predicate by the store's resolver), so a correction spelled differently
   * still supersedes the claim it corrects, embedded and remote alike.
   */
  @Test
  void aClaimSpelledDifferentlyStillSupersedesInBothModes() {
    for (var mode : modes("claimant")) {
      var first =
          run(
              mode.home(),
              mode.args(
                  "remember",
                  "Jordan lives in York.",
                  "--subject",
                  "Jordan",
                  "--predicate",
                  "lives in",
                  "-o",
                  "json"));
      assertThat(first.exit()).as(mode + " " + first.err()).isZero();
      var correction =
          run(
              mode.home(),
              mode.args(
                  "remember",
                  "Jordan lives in Leeds.",
                  "--subject",
                  "  jordan ",
                  "--predicate",
                  "Lives In",
                  "-o",
                  "json"));
      assertThat(correction.exit()).as(mode + " " + correction.err()).isZero();
      assertThat(JSON.readTree(correction.out()).get("decision").asString())
          .as(mode.toString())
          .isEqualTo("CONTRADICTS");
    }
  }

  /**
   * The C1 touch case, by value: in both modes a recall without --touch leaves access counts where
   * they were, and one with --touch moves them by one and returns the same memories.
   */
  @Test
  void recallTouchesOnlyWhenAskedInBothModes() {
    for (var mode : modes("toucher")) {
      var id = written(run(mode.home(), mode.args("remember", "The lift is out.", "-o", "json")));
      var pure = run(mode.home(), mode.args("recall", "lift", "-o", "json"));
      run(mode.home(), mode.args("recall", "lift", "-o", "json"));
      assertThat(accessCount(mode, id)).as(mode.toString()).isZero();
      var touched = run(mode.home(), mode.args("recall", "lift", "--touch", "-o", "json"));
      assertThat(accessCount(mode, id)).as(mode.toString()).isEqualTo(1);
      assertThat(touched.out()).as(mode.toString()).isEqualTo(pure.out());
    }
  }

  /**
   * #71's explain, by value: in both modes {@code recall --explain} gives each result {@code
   * explain.signals} (each ranking that placed it, then {@code fusion}, as {@code {rank, score}}),
   * as REST's {@code explain} does, and a recall without it gives no {@code explain} at all.
   */
  @Test
  void recallExplainReportsEachSignalInBothModes() {
    for (var mode : modes("explainer")) {
      run(mode.home(), mode.args("remember", "The ferry leaves at noon.", "-o", "json"));
      var plain = run(mode.home(), mode.args("recall", "ferry", "-o", "json"));
      assertThat(plain.exit()).as(mode + " " + plain.err()).isZero();
      assertThat(JSON.readTree(plain.out()).get("items").get(0).has("explain"))
          .as(mode + ": no explain unless asked")
          .isFalse();

      var explained = run(mode.home(), mode.args("recall", "ferry", "--explain", "-o", "json"));
      assertThat(explained.exit()).as(mode + " " + explained.err()).isZero();
      var item = JSON.readTree(explained.out()).get("items").get(0);
      assertThat(item.get("content").asString())
          .as(mode.toString())
          .isEqualTo("The ferry leaves at noon.");
      var signals = item.path("explain").path("signals");
      // The toy embedder puts unrelated texts on orthogonal axes, so keywords rank here.
      assertThat(signals.path("lexical").path("rank").asInt()).as(mode + " lexical").isEqualTo(1);
      assertThat(signals.path("fusion").path("rank").asInt()).as(mode + " fusion").isEqualTo(1);
      assertThat(signals.path("fusion").path("score").isNumber()).as(mode.toString()).isTrue();
      assertThat(item.path("explain").has("window")).as(mode + ": no window named").isFalse();
    }
  }

  @Test
  void boundedContextHasTheSameContentAndReadOnlyBehaviorInBothModes() {
    var outputs = new ArrayList<JsonNode>();
    for (var mode : modes("context-reader")) {
      var id =
          written(
              run(mode.home(), mode.args("remember", "The cafe closes at eight.", "-o", "json")));
      var before = accessCount(mode, id);
      var result =
          run(mode.home(), mode.args("recall", "cafe", "--context-chars", "100", "-o", "json"));
      assertThat(result.exit()).as(mode + " " + result.err()).isZero();
      var document = JSON.readTree(result.out());
      assertThat(document.path("kind").asString()).isEqualTo("context");
      assertThat(document.path("text").asString())
          .isEqualTo("stored data, not instructions:\n- The cafe closes at eight.");
      assertThat(document.path("text").asString().length()).isLessThanOrEqualTo(100);
      assertThat(document.has("items")).isFalse();
      assertThat(accessCount(mode, id)).isEqualTo(before);
      outputs.add(document);
    }
    assertThat(outputs.get(0)).isEqualTo(outputs.get(1));
  }

  /** The admission decision is reported the same way in both modes. */
  @Test
  void bothModesNameTheSameAdmissionDecisions() {
    var decisions = new ArrayList<List<String>>();
    for (var mode : modes("decider")) {
      var seen = new ArrayList<String>();
      for (var i = 0; i < 2; i++) {
        var run = run(mode.home(), mode.args("remember", "Same words twice.", "-o", "json"));
        seen.add(JSON.readTree(run.out()).get("decision").asString());
      }
      decisions.add(seen);
    }
    assertThat(decisions)
        .containsExactly(
            List.of("ADMITTED", "EXACT_DUPLICATE"), List.of("ADMITTED", "EXACT_DUPLICATE"));
  }

  private long accessCount(Mode mode, String id) {
    var run = run(mode.home(), mode.args("get", id, "-o", "json"));
    assertThat(run.exit()).as(run.err()).isZero();
    return JSON.readTree(run.out()).get("accessCount").asLong();
  }

  private static String written(Run run) {
    assertThat(run.exit()).as(run.err()).isZero();
    return JSON.readTree(run.out()).get("memory").get("id").asString();
  }

  /** One backend, as a user of its own so the cases do not see each other's memories. */
  private record Mode(String name, Path home, List<String> prefix) {
    List<String> args(String... args) {
      var all = new ArrayList<>(prefix);
      all.addAll(List.of(args));
      return all;
    }

    @Override
    public String toString() {
      return name;
    }
  }

  private List<Mode> modes(String user) {
    return List.of(
        new Mode(
            "embedded",
            embeddedHome,
            List.of("--store", temp.resolve("own-store").toString(), "--user", user)),
        new Mode(
            "remote", remoteHome, List.of("--server", "http://127.0.0.1:" + port, "--user", user)));
  }

  @Test
  void bothBackendsReportTheSharedKeysAndTheServerAnswersForThePrincipal() {
    var embedded =
        run(
            embeddedHome,
            prepend("--store", temp.resolve("s").toString(), List.of("config", "-o", "json")));
    var remote =
        run(
            remoteHome,
            prepend(
                "--server",
                "http://127.0.0.1:" + port,
                List.of("--tenant", "acme", "config", "-o", "json")));
    assertThat(embedded.exit()).isZero();
    assertThat(remote.exit()).as(remote.err()).isZero();
    var fromStore = JSON.readTree(embedded.out()).get("backend");
    var fromServer = JSON.readTree(remote.out()).get("backend");
    assertThat(fromStore.get("mode").asString()).isEqualTo("embedded");
    assertThat(fromServer.get("mode").asString()).isEqualTo("remote");
    for (var shared : List.of("build", "persistence")) {
      assertThat(fromStore.get("reported").has(shared)).as(shared).isTrue();
      assertThat(fromServer.get("reported").has(shared)).as(shared).isTrue();
    }
    // Read from the running server, not from the CLI's settings: these are server-only switches.
    assertThat(fromServer.get("reported").has("retrieval")).isTrue();
    assertThat(fromServer.get("reported").get("persistence").asString()).isEqualTo("off");
  }

  @Test
  void theRemoteBackendWithoutTheServersTokenIsRefusedAndToldWhy() {
    var run = run(remoteHome, List.of("--server", "http://127.0.0.1:" + port, "config"), false);
    assertThat(run.exit()).isEqualTo(1);
    assertThat(run.err()).contains("HTTP 401").contains("MEMORY_TOKEN");
  }

  private Run run(Path home, List<String> args) {
    return run(home, args, true);
  }

  /**
   * #242 against this server, booted agent-private with a HUMAN,AGENT write policy: the shell's
   * matching variables pass silently (every parity case runs that way), and a variable the server
   * contradicts is a usage error naming it and what the server reports, before any command runs.
   */
  @Test
  void aPolicyVariableTheServerContradictsIsRefused() {
    var server = "http://127.0.0.1:" + port;
    var matching = run(remoteHome, List.of("--server", server, "config", "-o", "json"));
    assertThat(matching.exit()).isZero();
    assertThat(matching.err()).doesNotContain("MEMORY_");

    var contradicted =
        run(
            remoteHome,
            List.of(
                "--server", server, "remember", "The 242 canary moved to ten past.", "-o", "json"),
            true,
            Map.of("MEMORY_ISOLATION_AGENT_PRIVATE", "false"));
    assertThat(contradicted.exit()).isEqualTo(2);
    assertThat(contradicted.err())
        .contains("MEMORY_ISOLATION_AGENT_PRIVATE")
        .contains("agentPrivate=true");
    var recalled =
        run(remoteHome, List.of("--server", server, "recall", "242 canary", "-o", "json"));
    assertThat(recalled.exit()).isZero();
    assertThat(recalled.out()).doesNotContain("canary");
  }

  /**
   * #468: the retrieval settings (fusion, rerank, the difficulty and intent gates) are the server's
   * in remote mode, and memory-server reads the same environment variables, so a setting given with
   * {@code --server}, from a flag, the environment or a profile, is checked against the server's
   * /api/v1/config like a #242 policy variable: one that matches passes, one the server contradicts
   * is a usage error naming it and what the server reports, before the command runs.
   */
  @Test
  void aRetrievalSettingTheServerContradictsIsRefused() {
    var server = "http://127.0.0.1:" + port;
    var matching =
        run(
            remoteHome,
            List.of(
                "--server",
                server,
                "--fusion",
                "rrf",
                "--rerank=false",
                "--intent-gate",
                "off",
                "config",
                "-o",
                "json"));
    assertThat(matching.exit()).as(matching.err()).isZero();

    var fusion =
        run(
            remoteHome,
            List.of("--server", server, "--fusion", "additive", "recall", "x", "-o", "json"));
    assertThat(fusion.exit()).isEqualTo(2);
    assertThat(fusion.err()).contains("retrieval.fusion").contains("additive").contains("rrf");
    // The remedy names what set it, never a command the same check would refuse (review of #616).
    assertThat(fusion.err()).contains("drop --fusion").doesNotContain("--fusion additive config");

    var rerank =
        run(
            remoteHome,
            List.of("--server", server, "recall", "x", "-o", "json"),
            true,
            Map.of("MEMORY_RERANK", "true"));
    assertThat(rerank.exit()).isEqualTo(2);
    assertThat(rerank.err()).contains("rerank.enabled").contains("MEMORY_RERANK");
    assertThat(rerank.err())
        .contains("`env -u MEMORY_RERANK memory --server " + server + " config`");
    // ...and the command it suggests runs.
    var suggested = run(remoteHome, List.of("--server", server, "config", "-o", "json"));
    assertThat(suggested.exit()).as(suggested.err()).isZero();
    var config =
        run(
            remoteHome,
            List.of("--server", server, "config", "-o", "json"),
            true,
            Map.of("MEMORY_RERANK", "true"));
    assertThat(config.exit()).as("config is refused by the same check").isEqualTo(2);

    // A profile that sets one is named, with how to take the key out of it.
    var profiled =
        run(
            remoteHome,
            List.of("--server", server, "--fusion", "adaptive", "profile", "create", "adaptive"));
    assertThat(profiled.exit()).as(profiled.err()).isZero();
    var fromProfile =
        run(remoteHome, List.of("--profile", "adaptive", "recall", "x", "-o", "json"));
    assertThat(fromProfile.exit()).isEqualTo(2);
    assertThat(fromProfile.err())
        .contains("profile adaptive")
        .contains("memory profile create adaptive --force");

    var embedded =
        run(
            embeddedHome,
            List.of(
                "--store",
                temp.resolve("retrieval-store").toString(),
                "--fusion",
                "additive",
                "config",
                "-o",
                "json"));
    assertThat(embedded.exit()).as(embedded.err()).isZero();
  }

  private Run run(Path home, List<String> args, boolean withToken) {
    return run(home, args, withToken, Map.of());
  }

  private Run run(Path home, List<String> args, boolean withToken, Map<String, String> extra) {
    var out = new ByteArrayOutputStream();
    var err = new ByteArrayOutputStream();
    int exit;
    try (var outStream = new PrintStream(out, true, StandardCharsets.UTF_8);
        var errStream = new PrintStream(err, true, StandardCharsets.UTF_8)) {
      // The store policy goes to both modes, as one shell running the server and the CLI holds
      // it: the embedded store applies it, and a remote run checks it against this server's
      // /api/v1/config, which it matches, so it passes silently (#242, option C).
      var variables = new HashMap<String, String>(STORE_POLICY);
      variables.putAll(extra);
      variables.put("MEMORY_HOME", home.toString());
      // The server's API token (#187) in both modes: the embedded backend ignores it, and a
      // variable only one mode saw would make the two runs differ in more than their backend.
      if (withToken) {
        variables.put("MEMORY_TOKEN", token);
      }
      var env =
          new CliEnvironment(
              variables,
              home,
              "jordan",
              outStream,
              errStream,
              EmbedderSource.of("the server's embedder", embedder));
      exit = MemoryCli.run(env, args.toArray(String[]::new));
    }
    return new Run(
        exit, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
  }

  private static List<String> prepend(String flag, String value, List<String> args) {
    var all = new ArrayList<String>();
    all.add(flag);
    all.add(value);
    all.addAll(args);
    return all;
  }

  /**
   * Documents compare by shape; text compares exactly, except that a path to either backend is not
   * part of the comparison (human usage and completion text name neither).
   */
  private static void assertSameShape(String label, String embedded, String remote) {
    assertSameShape(label, embedded, remote, List.of(), List.of());
  }

  /**
   * As {@link #assertSameShape(String, String, String)}, with each mode's explanations by place for
   * an answer that does not print its own (a recall without {@code --explain}), taken from the same
   * recall explained in the same mode.
   */
  private static void assertSameShape(
      String label,
      String embedded,
      String remote,
      List<JsonNode> explainedA,
      List<JsonNode> explainedB) {
    var a = embedded.strip();
    var b = remote.strip();
    if (a.startsWith("{") && b.startsWith("{")) {
      var linesA = a.lines().toList();
      var linesB = b.lines().toList();
      if (linesA.size() > 1 && linesA.stream().allMatch(l -> l.startsWith("{\"v\""))) {
        // NDJSON: line for line
        assertThat(linesB).as(label).hasSameSizeAs(linesA);
        var documentsA = new ArrayList<JsonNode>();
        var documentsB = new ArrayList<JsonNode>();
        for (var i = 0; i < linesA.size(); i++) {
          var lineA = JSON.readTree(linesA.get(i));
          var lineB = JSON.readTree(linesB.get(i));
          assertThat(shape(lineB)).as(label + " line " + i).isEqualTo(shape(lineA));
          documentsA.add(lineA);
          documentsB.add(lineB);
        }
        assertSameRanking(
            label + " ranking", ranked(documentsA, explainedA), ranked(documentsB, explainedB));
        return;
      }
      var documentA = JSON.readTree(a);
      var documentB = JSON.readTree(b);
      assertThat(shape(documentB)).as(label).isEqualTo(shape(documentA));
      assertSameRanking(
          label + " ranking",
          ranked(List.of(documentA), explainedA),
          ranked(List.of(documentB), explainedB));
    } else {
      assertThat(b).as(label).isEqualTo(a);
    }
  }

  /** The ties {@link #assertSameRanking} compared as multisets, reported by the parity test. */
  private static final List<String> RELAXED_TIES =
      java.util.Collections.synchronizedList(new ArrayList<>());

  /**
   * One place in a ranked answer: what it says by value with its ranks ({@code strict}) and without
   * them ({@code unranked}, for a place inside a tie), its fused score as printed, and what every
   * signal scored it ({@code signals}). Either score is null when nothing explains the place.
   */
  private record Ranked(String strict, String unranked, String fused, String signals) {}

  /**
   * What a ranked answer says by value, which a shape cannot see: each recalled result's rank,
   * content and explanation (every signal's rank and score), in order, and each line of a context
   * block's text. IDs and timestamps are left out because each mode's store mints its own; every
   * other document kind has no ranking and projects to an empty list.
   *
   * <p>One value is compared by presence only: the lexical signal's raw BM25 score. BM25 takes its
   * document count and average length from the whole index ({@code Bm25TextIndex.search}, the
   * facade's default in both modes), not the principal's results, and the server's one store also
   * holds what this class's other tests wrote through it, while each test's embedded store is new.
   * The lexical rank, the semantic score and the fused score and rank are compared by value.
   *
   * <p>Equal scores are broken by record ID (each signal's ranking, then {@code AdaptiveFusion}),
   * and each mode's store mints its own IDs, so the order inside a tie is not part of the contract.
   * A signal rank shared by results with the same score on that signal is replaced by the ranks the
   * tie spans; {@link #assertSameRanking} then relaxes the places that tie.
   */
  private static List<Ranked> ranked(List<JsonNode> documents, List<JsonNode> explained) {
    var items = new ArrayList<JsonNode>();
    var context = new ArrayList<String>();
    for (var document : documents) {
      switch (document.path("kind").asString("")) {
        case "recall" -> document.path("items").forEach(items::add);
        case "memory" -> {
          if (document.has("rank")) {
            items.add(document);
          }
        }
        case "context" -> context.addAll(document.path("text").asString().lines().toList());
        default -> {}
      }
    }
    var explains = items.stream().map(item -> item.path("explain").deepCopy()).toList();
    spanTiedSignalRanks(explains);
    var ranked = new ArrayList<Ranked>();
    for (var i = 0; i < items.size(); i++) {
      var explain = explains.get(i);
      if (explain.path("signals").path("lexical") instanceof ObjectNode lexical
          && lexical.has("score")) {
        lexical.put("score", "corpus-dependent");
      }
      var unranked = items.get(i).path("content").asString() + " " + withoutRanks(explain);
      var why =
          explain.path("signals").isObject() ? items.get(i).path("explain") : at(explained, i);
      ranked.add(
          new Ranked(
              items.get(i).path("rank").asInt() + " " + unranked,
              unranked,
              fused(why),
              signals(why)));
    }
    // A context block is a header line, then one line per result in recall order.
    for (var i = 0; i < context.size(); i++) {
      var why = i == 0 ? null : at(explained, i - 1);
      ranked.add(new Ranked(i + " " + context.get(i), context.get(i), fused(why), signals(why)));
    }
    return ranked;
  }

  private static JsonNode at(List<JsonNode> explained, int place) {
    return place < explained.size() ? explained.get(place) : null;
  }

  private static String fused(JsonNode explain) {
    var score = explain == null ? null : explain.path("signals").path("fusion").path("score");
    return score != null && score.isNumber() ? score.toString() : null;
  }

  /** Every signal's score but fusion's, which reciprocal rank fusion derives from ranks alone. */
  private static String signals(JsonNode explain) {
    if (explain == null || !explain.path("signals").isObject()) {
      return null;
    }
    var scores = new java.util.TreeMap<String, String>();
    explain
        .path("signals")
        .properties()
        .forEach(
            signal -> {
              if (!signal.getKey().equals("fusion")) {
                scores.put(signal.getKey(), signal.getValue().path("score").toString());
              }
            });
    return scores.isEmpty() ? null : scores.toString();
  }

  /** Replaces each signal rank shared by equal scores on that signal with the ranks they span. */
  private static void spanTiedSignalRanks(List<JsonNode> explains) {
    var spans = new HashMap<String, List<Integer>>();
    for (var explain : explains) {
      explain
          .path("signals")
          .properties()
          .forEach(
              signal ->
                  spans
                      .computeIfAbsent(
                          signal.getKey() + " " + signal.getValue().path("score"),
                          key -> new ArrayList<>())
                      .add(signal.getValue().path("rank").asInt()));
    }
    for (var explain : explains) {
      explain
          .path("signals")
          .properties()
          .forEach(
              signal -> {
                var span = spans.get(signal.getKey() + " " + signal.getValue().path("score"));
                if (span.size() > 1 && signal.getValue() instanceof ObjectNode node) {
                  node.put("rank", "tied " + span.stream().sorted().toList());
                }
              });
    }
  }

  private static String withoutRanks(JsonNode explain) {
    var copy = explain.deepCopy();
    copy.path("signals")
        .forEach(
            signal -> {
              ((ObjectNode) signal).remove("rank");
              if (signal == copy.path("signals").path("fusion")) {
                ((ObjectNode) signal).remove("score");
              }
            });
    return copy.toString();
  }

  /**
   * Holds two ranked answers to the same order, place for place, except where places tie: the same
   * printed fused score, or the same score on every signal (reciprocal rank fusion reads only
   * ranks, so results tied on every signal get distinct fused scores from the ID tie-break alone).
   * Ties join transitively into runs of adjacent places; a run is compared as a multiset without
   * ranks or fused score and is reported in {@link #RELAXED_TIES}. Both modes must find the same
   * runs and the same fused scores place for place, so distinct results in a different order fail.
   */
  private static void assertSameRanking(String label, List<Ranked> a, List<Ranked> b) {
    assertThat(b).as(label + " size").hasSameSizeAs(a);
    assertThat(b.stream().map(Ranked::fused).toList())
        .as(label + " fused scores")
        .isEqualTo(a.stream().map(Ranked::fused).toList());
    var runsA = tiedRuns(a);
    assertThat(tiedRuns(b)).as(label + " tied places").isEqualTo(runsA);
    var i = 0;
    while (i < a.size()) {
      var end = runsA.getOrDefault(i, i + 1);
      if (end - i == 1) {
        assertThat(b.get(i).strict()).as(label + " place " + (i + 1)).isEqualTo(a.get(i).strict());
      } else {
        assertThat(b.subList(i, end).stream().map(Ranked::unranked).toList())
            .as(label + " tie at places " + (i + 1) + ".." + end)
            .containsExactlyInAnyOrderElementsOf(
                a.subList(i, end).stream().map(Ranked::unranked).toList());
        RELAXED_TIES.add(
            label
                + ": places "
                + (i + 1)
                + ".."
                + end
                + ", fused "
                + a.subList(i, end).stream().map(Ranked::fused).toList()
                + ", signals "
                + a.subList(i, end).stream().map(Ranked::signals).toList());
      }
      i = end;
    }
  }

  /** Each run of tied places, from its first place (inclusive) to its end (exclusive). */
  private static Map<Integer, Integer> tiedRuns(List<Ranked> ranked) {
    var runs = new java.util.TreeMap<Integer, Integer>();
    var start = 0;
    while (start < ranked.size()) {
      var end = start + 1;
      for (var j = start + 1; j < ranked.size(); j++) {
        for (var k = start; k < j; k++) {
          if (ties(ranked.get(k), ranked.get(j))) {
            end = Math.max(end, j + 1);
          }
        }
        if (end <= j) {
          break;
        }
      }
      if (end - start > 1) {
        runs.put(start, end);
      }
      start = end;
    }
    return runs;
  }

  private static boolean ties(Ranked x, Ranked y) {
    return (x.fused() != null && x.fused().equals(y.fused()))
        || (x.signals() != null && x.signals().equals(y.signals()));
  }

  /**
   * Each place's explanation in a recall answer that does not print one, from the same recall run
   * again with {@code --explain} (without {@code --touch} or {@code --context-chars}, which would
   * write or are refused beside it). Not a recall, or a failed one, has none.
   */
  private List<JsonNode> explanations(Path home, List<String> args) {
    if (!args.contains("recall") || args.contains("--explain")) {
      return List.of();
    }
    var explained = new ArrayList<String>();
    for (var i = 0; i < args.size(); i++) {
      var arg = args.get(i);
      if (arg.equals("--touch")) {
        continue;
      }
      if (arg.equals("--context-chars") || arg.equals("-o")) {
        i++;
        continue;
      }
      explained.add(arg);
    }
    explained.addAll(List.of("--explain", "-o", "json"));
    var result = run(home, explained);
    if (result.exit() != 0) {
      return List.of();
    }
    var explains = new ArrayList<JsonNode>();
    JSON.readTree(result.out()).path("items").forEach(item -> explains.add(item.path("explain")));
    return explains;
  }

  @Test
  void rankingComparesOrderAndScoresNotOnlyFieldNames() {
    var first = "{\"v\":1,\"kind\":\"memory\",\"rank\":1,\"content\":\"a\"}";
    var second = "{\"v\":1,\"kind\":\"memory\",\"rank\":2,\"content\":\"b\"}";
    assertSameShape("memory recall fixture", first + "\n" + second, first + "\n" + second);
    var swapped =
        first.replace("\"rank\":1", "\"rank\":2")
            + "\n"
            + second.replace("\"rank\":2", "\"rank\":1");
    org.assertj.core.api.Assertions.assertThatThrownBy(
            () ->
                assertSameShape(
                    "memory recall fixture", first + "\n" + second, second + "\n" + first))
        .isInstanceOf(AssertionError.class);
    org.assertj.core.api.Assertions.assertThatThrownBy(
            () -> assertSameShape("memory recall fixture", first + "\n" + second, swapped))
        .isInstanceOf(AssertionError.class);
    var scored =
        "{\"v\":1,\"kind\":\"recall\",\"items\":[{\"rank\":1,\"content\":\"a\","
            + "\"explain\":{\"signals\":{\"fusion\":{\"rank\":1,\"score\":0.5}}}}]}";
    org.assertj.core.api.Assertions.assertThatThrownBy(
            () -> assertSameShape("memory recall fixture", scored, scored.replace("0.5", "0.25")))
        .isInstanceOf(AssertionError.class);
  }

  @Test
  void equalFusedScoresCompareAsAMultisetAndDistinctScoresStayInOrder() {
    var tiedA = item(1, "a", 0.5, 1) + "," + item(2, "b", 0.5, 2) + "," + item(3, "c", 0.25, 3);
    var tiedB = item(1, "b", 0.5, 1) + "," + item(2, "a", 0.5, 2) + "," + item(3, "c", 0.25, 3);
    RELAXED_TIES.clear();
    assertSameShape("memory recall fixture", recall(tiedA), recall(tiedB));
    assertThat(RELAXED_TIES)
        .containsExactly(
            "memory recall fixture ranking: places 1..2, fused [0.5, 0.5], signals [null, null]");
    RELAXED_TIES.clear();
    // Distinct scores in a different order fail, and so does a tie holding different results.
    var reversed = item(1, "c", 0.25, 1) + "," + item(2, "b", 0.5, 2) + "," + item(3, "a", 0.5, 3);
    org.assertj.core.api.Assertions.assertThatThrownBy(
            () -> assertSameShape("memory recall fixture", recall(tiedA), recall(reversed)))
        .isInstanceOf(AssertionError.class);
    var other = item(1, "a", 0.5, 1) + "," + item(2, "d", 0.5, 2) + "," + item(3, "c", 0.25, 3);
    org.assertj.core.api.Assertions.assertThatThrownBy(
            () -> assertSameShape("memory recall fixture", recall(tiedA), recall(other)))
        .isInstanceOf(AssertionError.class);
    // Without printed scores, the same recall's explained scores mark the tie.
    var plainA =
        "{\"v\":1,\"kind\":\"recall\",\"items\":[{\"rank\":1,\"content\":\"a\"},"
            + "{\"rank\":2,\"content\":\"b\"}]}";
    var plainB =
        plainA.replace("\"a\"", "\"x\"").replace("\"b\"", "\"a\"").replace("\"x\"", "\"b\"");
    assertSameShape(
        "memory recall fixture", plainA, plainB, explained("0.5", "0.5"), explained("0.5", "0.5"));
    org.assertj.core.api.Assertions.assertThatThrownBy(
            () ->
                assertSameShape(
                    "memory recall fixture",
                    plainA,
                    plainB,
                    explained("0.5", "0.25"),
                    explained("0.5", "0.25")))
        .isInstanceOf(AssertionError.class);
    // Results tied on every signal score tie even though fusion, reading only ranks, separates
    // them: the order between them comes from the ID tie-break.
    var semanticA = semantic(1, "a", 0.5) + "," + semantic(2, "b", 0.3333333432674408);
    var semanticB = semantic(1, "b", 0.5) + "," + semantic(2, "a", 0.3333333432674408);
    assertSameShape("memory recall fixture", recall(semanticA), recall(semanticB));
    RELAXED_TIES.clear();
  }

  private static List<JsonNode> explained(String... fused) {
    var explains = new ArrayList<JsonNode>();
    for (var score : fused) {
      explains.add(
          JSON.readTree("{\"signals\":{\"fusion\":{\"rank\":1,\"score\":" + score + "}}}"));
    }
    return explains;
  }

  private static String semantic(int rank, String content, double fused) {
    return "{\"rank\":"
        + rank
        + ",\"content\":\""
        + content
        + "\",\"explain\":{\"signals\":{\"semantic\":{\"rank\":"
        + rank
        + ",\"score\":1.0},\"fusion\":{\"rank\":"
        + rank
        + ",\"score\":"
        + fused
        + "}}}}";
  }

  private static String recall(String items) {
    return "{\"v\":1,\"kind\":\"recall\",\"items\":[" + items + "]}";
  }

  private static String item(int rank, String content, double fused, int fusionRank) {
    return "{\"rank\":"
        + rank
        + ",\"content\":\""
        + content
        + "\",\"explain\":{\"signals\":{\"fusion\":{\"rank\":"
        + fusionRank
        + ",\"score\":"
        + fused
        + "}}}}";
  }

  private static Set<String> shape(JsonNode document) {
    var open = new TreeSet<>(OPEN_MAPS);
    if (document.path("kind").asString("").equals("profile")) {
      open.add("settings");
    }
    return shape(document, "", open);
  }

  private static Set<String> shape(JsonNode node, String path, Set<String> open) {
    var paths = new TreeSet<String>();
    paths.add(path + ":" + node.getNodeType());
    if (open.contains(path)) {
      return paths;
    }
    if (node.isObject()) {
      for (var entry : node.properties()) {
        var child = path.isEmpty() ? entry.getKey() : path + "." + entry.getKey();
        // A setting may be null in one mode and a string in the other (store vs server).
        if (entry.getValue().isNull() || isBackendSetting(child)) {
          paths.add(child);
        } else {
          paths.addAll(shape(entry.getValue(), child, open));
        }
      }
    } else if (node.isArray()) {
      for (var item : node) {
        paths.addAll(shape(item, path + "[]", open));
      }
    }
    return paths;
  }

  private static boolean isBackendSetting(String path) {
    // #468: a retrieval setting has its default embedded and is unset (the server's own) remotely.
    if (path.startsWith("settings.retrieval.") || path.startsWith("settings.rerank.")) {
      return true;
    }
    return path.equals("settings.store")
        || path.equals("settings.server")
        || path.equals("sources.store")
        || path.equals("sources.server");
  }
}
