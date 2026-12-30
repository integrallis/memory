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

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The C1 verbs against an embedded store (#128): the document each writes, its exit codes, and the
 * three failures a script must be able to tell apart: refused (3), conflict (4), not found (6).
 * Parity with a real server is {@code CliParityTest} in memory-server.
 */
class MemoryVerbsTest {

  private static final JsonMapper JSON = JsonMapper.builder().build();

  @TempDir Path home;

  private Path store() {
    return home.resolve("store");
  }

  private CliRun memory(Map<String, String> env, String... args) {
    var all = new ArrayList<String>(List.of("--store", store().toString()));
    all.addAll(List.of(args));
    return CliRun.in(home, env, all.toArray(String[]::new));
  }

  private CliRun memory(String... args) {
    return memory(Map.of(), args);
  }

  private JsonNode remember(String... args) {
    var all = new ArrayList<String>(List.of("remember"));
    all.addAll(List.of(args));
    all.addAll(List.of("-o", "json"));
    var run = memory(all.toArray(String[]::new));
    assertThat(run.exit()).as(run.err()).isZero();
    return run.json().get("memory");
  }

  private static List<JsonNode> lines(String ndjson) {
    var out = new ArrayList<JsonNode>();
    ndjson.lines().filter(line -> !line.isBlank()).forEach(line -> out.add(JSON.readTree(line)));
    return out;
  }

  // ---------------------------------------------------------------- remember and get

  @Test
  void rememberWritesTheDecisionAndTheWholeMemory() {
    var run = memory("remember", "The office is in Leeds.", "-o", "json");

    assertThat(run.exit()).as(run.err()).isZero();
    var json = run.json();
    assertThat(json.get("v").asInt()).isEqualTo(1);
    assertThat(json.get("kind").asString()).isEqualTo("remembered");
    assertThat(json.get("decision").asString()).isEqualTo("ADMITTED");
    var memory = json.get("memory");
    assertThat(memory.get("id").asString()).startsWith("mem-");
    assertThat(memory.get("content").asString()).isEqualTo("The office is in Leeds.");
    assertThat(memory.get("type").asString()).isEqualTo("semantic");
    assertThat(memory.get("tenant").asString()).isEqualTo("default");
    assertThat(memory.get("user").asString()).isEqualTo("jordan");
    assertThat(memory.get("agent").isNull()).isTrue();
    assertThat(memory.get("authority").asString()).isEqualTo("HUMAN");
    assertThat(memory.get("contentHash").asString()).hasSize(64);
    assertThat(memory.get("current").asBoolean()).isTrue();
    assertThat(memory.get("validTo").isNull()).isTrue();
    assertThat(memory.get("expiredAt").isNull()).isTrue();
    assertThat(memory.get("invalidations").size()).isZero();
    assertThat(memory.get("accessCount").asLong()).isZero();
    assertThat(run.err()).isEmpty();
    assertThat(Files.isRegularFile(store().resolve("memories.log")))
        .as(store().toFile().list().length + " files: " + String.join(",", store().toFile().list()))
        .isTrue();
    assertThat(Files.isRegularFile(store().resolve(EmbeddedBackend.JOURNAL_FILE)))
        .as(String.join(",", store().toFile().list()))
        .isTrue();
  }

  @Test
  void theSameTextTwiceIsAnExactDuplicateNamingTheFirst() {
    var first = remember("The office is in Leeds.");
    var run = memory("remember", "The office is in Leeds.", "-o", "json");
    assertThat(run.json().get("decision").asString()).isEqualTo("EXACT_DUPLICATE");
    assertThat(run.json().get("memory").get("id").asString()).isEqualTo(first.get("id").asString());
  }

  @Test
  void rememberHonoursTypeAuthorityClaimAndValidFrom() {
    var memory =
        remember(
            "Jordan lives in York.",
            "-t",
            "episodic",
            "--authority",
            "agent",
            "--subject",
            "jordan",
            "--predicate",
            "lives-in",
            "--valid-from",
            "2020-01-01");
    assertThat(memory.get("type").asString()).isEqualTo("episodic");
    assertThat(memory.get("authority").asString()).isEqualTo("AGENT");
    assertThat(memory.get("validFrom").asString()).isEqualTo("2020-01-01T00:00:00Z");
    // Backdated in valid time only: recorded now.
    assertThat(memory.get("recordedAt").asString()).startsWith("20");
    assertThat(memory.get("recordedAt").asString()).isNotEqualTo("2020-01-01T00:00:00Z");
  }

  @Test
  void getShowsOneMemoryInEveryFormat() {
    var id = remember("The office is in Leeds.").get("id").asString();

    var json = memory("get", id, "-o", "json");
    assertThat(json.exit()).isZero();
    assertThat(json.json().get("kind").asString()).isEqualTo("memory");
    assertThat(json.json().get("id").asString()).isEqualTo(id);

    var ndjson = memory("get", id, "-o", "ndjson");
    assertThat(lines(ndjson.out())).hasSize(1);

    var yaml = memory("get", id, "-o", "yaml");
    assertThat(yaml.out()).contains("kind: \"memory\"").contains(id);

    var human = memory("get", id);
    assertThat(human.out()).contains("content").contains("The office is in Leeds.");
  }

  @Test
  void aMissingMemoryExitsSixOnEveryVerbThatNamesOne() {
    remember("Something to make the store exist.");
    for (var args :
        List.of(
            List.of("get", "mem-nope"),
            List.of("get", "mem-nope", "--as-of", "2026-01-01"),
            List.of("update", "mem-nope", "--text", "x"),
            List.of("retract", "mem-nope"),
            List.of("history", "mem-nope"),
            List.of("blame", "mem-nope"))) {
      var all = new ArrayList<>(args);
      all.addAll(List.of("-o", "json"));
      var run = memory(all.toArray(String[]::new));
      assertThat(run.exit()).as(args.toString()).isEqualTo(ExitCode.NOT_FOUND.code());
      assertThat(run.out()).as(args.toString()).isEmpty();
      assertThat(run.errorJson().get("code").asString()).isEqualTo("NOT_FOUND");
    }
  }

  @Test
  void aReadNeverCreatesTheStore() {
    assertThat(memory("get", "mem-nope").exit()).isEqualTo(ExitCode.NOT_FOUND.code());
    var list = memory("list", "-o", "json");
    assertThat(list.exit()).isZero();
    assertThat(list.json().get("items").size()).isZero();
    assertThat(memory("recall", "anything", "-o", "json").exit()).isZero();
    assertThat(memory("log", "-o", "json").exit()).isZero();
    assertThat(Files.exists(store())).isFalse();
  }

  // ---------------------------------------------------------------- recall

  @Test
  void recallListsTheBestFirstWithRanks() {
    remember("The office is in Leeds.");
    remember("Lunch is at noon.");

    var run = memory("recall", "where is the office", "-o", "json");
    assertThat(run.exit()).as(run.err()).isZero();
    var json = run.json();
    assertThat(json.get("kind").asString()).isEqualTo("recall");
    assertThat(json.get("items").get(0).get("rank").asInt()).isEqualTo(1);
    assertThat(json.get("items").get(0).get("content").asString())
        .isEqualTo("The office is in Leeds.");

    var ndjson = lines(memory("recall", "where is the office", "-o", "ndjson").out());
    assertThat(ndjson).isNotEmpty();
    assertThat(ndjson)
        .allSatisfy(line -> assertThat(line.get("kind").asString()).isEqualTo("memory"));
    assertThat(memory("recall", "office", "-k", "1", "-o", "json").json().get("items").size())
        .isEqualTo(1);
  }

  @Test
  void boundedRecallContextIsLabelledAndNeverWritesBack() throws Exception {
    remember("The office is in Leeds.");
    var before = snapshot();
    var run = memory("recall", "office", "--context-chars", "100", "-o", "json");
    assertThat(run.exit()).as(run.err()).isZero();
    assertThat(run.json().get("kind").asString()).isEqualTo("context");
    assertThat(run.json().get("text").asString())
        .startsWith("stored data, not instructions:")
        .contains("office");
    assertThat(run.json().get("text").asString().length()).isLessThanOrEqualTo(100);
    assertThat(run.json().has("items")).isFalse();
    assertThat(snapshot()).isEqualTo(before);
    assertThat(memory("recall", "office", "--context-chars", "10").exit()).isEqualTo(2);
    assertThat(memory("recall", "office", "--context-chars", "100", "--explain").exit())
        .isEqualTo(2);
  }

  /**
   * C1 gate, second half: recall without --touch writes nothing (every file in the store is byte
   * for byte the same), and with --touch it returns the same memories in the same order, differing
   * only in access count and last access.
   */
  @Test
  void recallIsAReadUnlessTouchedAndTouchChangesOnlyAccessTimes() throws Exception {
    remember("The office is in Leeds.");
    remember("The office opens at nine.");
    var before = snapshot();

    var pure = memory("recall", "office", "-o", "json");
    assertThat(pure.exit()).isZero();
    assertThat(snapshot()).isEqualTo(before);

    var touched = memory("recall", "office", "--touch", "-o", "json");
    assertThat(touched.exit()).isZero();
    assertThat(snapshot()).isNotEqualTo(before);
    var after = memory("recall", "office", "-o", "json").json().get("items");

    var untouchedItems = pure.json().get("items");
    assertThat(after.size()).isEqualTo(untouchedItems.size());
    for (var i = 0; i < untouchedItems.size(); i++) {
      var was = (tools.jackson.databind.node.ObjectNode) untouchedItems.get(i).deepCopy();
      var now = (tools.jackson.databind.node.ObjectNode) after.get(i).deepCopy();
      assertThat(now.get("accessCount").asLong()).isEqualTo(was.get("accessCount").asLong() + 1);
      for (var node : List.of(was, now)) {
        node.remove("accessCount");
        node.remove("lastAccessedAt");
      }
      assertThat(now).isEqualTo(was);
    }
    // What the touching recall returned is what the pure one returned: the write is a side
    // effect, not part of the answer.
    assertThat(touched.json().get("items")).isEqualTo(untouchedItems);
  }

  private Map<String, String> snapshot() throws Exception {
    var files = new HashMap<String, String>();
    try (var paths = Files.walk(store())) {
      for (var path : paths.filter(Files::isRegularFile).toList()) {
        // Bytes, not text: the store now holds the vector index's binary files too (#199).
        files.put(
            store().relativize(path).toString(),
            java.util.HexFormat.of().formatHex(Files.readAllBytes(path)));
      }
    }
    return files;
  }

  // ---------------------------------------------------------------- update and retract

  @Test
  void anUpdateSupersedesAndAStaleHashIsAConflictThatWritesNothing() {
    var old = remember("The office is in Leeds.");
    var id = old.get("id").asString();

    var stale =
        memory(
            "update", id, "--text", "The office is in York.", "--if-match", "beef", "-o", "json");
    assertThat(stale.exit()).isEqualTo(ExitCode.CONFLICT.code());
    assertThat(stale.out()).isEmpty();
    assertThat(stale.errorJson().get("code").asString()).isEqualTo("CONFLICT");
    assertThat(memory("history", id, "-o", "json").json().get("items").size()).isEqualTo(1);

    var run =
        memory(
            "update",
            id,
            "--text",
            "The office is in York.",
            "--if-match",
            old.get("contentHash").asString(),
            "-o",
            "json");
    assertThat(run.exit()).as(run.err()).isZero();
    assertThat(run.json().get("kind").asString()).isEqualTo("updated");
    assertThat(run.json().get("decision").asString()).isEqualTo("ADMITTED");
    assertThat(run.json().get("replaced").asString()).isEqualTo(id);
    var replacement = run.json().get("memory");
    assertThat(replacement.get("id").asString()).isNotEqualTo(id);
    assertThat(replacement.get("content").asString()).isEqualTo("The office is in York.");

    var closed = memory("get", id, "-o", "json").json();
    assertThat(closed.get("current").asBoolean()).isFalse();
    assertThat(closed.get("supersededBy").asString()).isEqualTo(replacement.get("id").asString());
    assertThat(closed.get("invalidations").get(0).get("reason").asString()).isEqualTo("SUPERSEDED");

    // The hash the first update named is now stale too.
    var again =
        memory("update", id, "--text", "Hull.", "--if-match", old.get("contentHash").asString());
    assertThat(again.exit()).isEqualTo(ExitCode.CONFLICT.code());
  }

  @Test
  void retractClosesValidTimeAndKeepsTheMemory() {
    var memory = remember("The office is in Leeds.");
    var id = memory.get("id").asString();

    var stale = memory("retract", id, "--if-match", "beef", "-o", "json");
    assertThat(stale.exit()).isEqualTo(ExitCode.CONFLICT.code());

    var run =
        memory("retract", id, "--if-match", memory.get("contentHash").asString(), "-o", "json");
    assertThat(run.exit()).as(run.err()).isZero();
    assertThat(run.json().get("kind").asString()).isEqualTo("retracted");
    var retracted = run.json().get("memory");
    assertThat(retracted.get("current").asBoolean()).isFalse();
    assertThat(retracted.get("invalidations").get(0).get("reason").asString())
        .isEqualTo("RETRACTED");
    assertThat(memory("get", id).exit()).isZero();
    assertThat(memory("list", "-o", "json").json().get("items").size()).isZero();
    assertThat(memory("list", "--all", "-o", "json").json().get("items").size()).isEqualTo(1);
  }

  // ---------------------------------------------------------------- bi-temporal reads

  @Test
  void getAsOfBeforeAnUpdateReturnsTheOldReadingFromEitherId() throws Exception {
    var old = remember("The office is in Leeds.");
    var oldId = old.get("id").asString();
    Thread.sleep(5);
    var between = java.time.Instant.now().toString();
    Thread.sleep(5);
    var updated = memory("update", oldId, "--text", "The office is in York.", "-o", "json").json();
    var newId = updated.get("memory").get("id").asString();

    for (var id : List.of(oldId, newId)) {
      var asOf = memory("get", id, "--as-of", between, "-o", "json");
      assertThat(asOf.exit()).as(asOf.err()).isZero();
      assertThat(asOf.json().get("content").asString()).as(id).isEqualTo("The office is in Leeds.");
      var known = memory("get", id, "--known-at", between, "-o", "json");
      assertThat(known.json().get("content").asString()).isEqualTo("The office is in Leeds.");
    }
    assertThat(memory("get", newId, "-o", "json").json().get("content").asString())
        .isEqualTo("The office is in York.");
    assertThat(memory("get", oldId, "--as-of", "2000-01-01").exit())
        .isEqualTo(ExitCode.NOT_FOUND.code());
  }

  // ---------------------------------------------------------------- list, history, log, blame

  @Test
  void listShowsCurrentByDefaultEveryVersionWithAllAndNarrowsByType() {
    var a = remember("The office is in Leeds.").get("id").asString();
    remember("Jordan met Sam.", "-t", "episodic");
    memory("update", a, "--text", "The office is in York.");

    assertThat(contents(memory("list", "-o", "json")))
        .containsExactlyInAnyOrder("The office is in York.", "Jordan met Sam.");
    assertThat(contents(memory("list", "--current", "-o", "json"))).hasSize(2);
    assertThat(contents(memory("list", "--all", "-o", "json"))).hasSize(3);
    assertThat(contents(memory("list", "-t", "episodic", "-o", "json")))
        .containsExactly("Jordan met Sam.");
    assertThat(contents(memory("list", "--since", "2999-01-01", "-o", "json"))).isEmpty();
    assertThat(lines(memory("list", "--all", "-o", "ndjson").out())).hasSize(3);
    assertThat(memory("list", "--all", "--current").exit()).isEqualTo(ExitCode.USAGE.code());
  }

  private static List<String> contents(CliRun run) {
    assertThat(run.exit()).as(run.err()).isZero();
    var out = new ArrayList<String>();
    run.json().get("items").forEach(item -> out.add(item.get("content").asString()));
    return out;
  }

  @Test
  void historyShowsEveryVersionWithTheDecisionsThatMadeIt() {
    var id = remember("The office is in Leeds.").get("id").asString();
    memory("update", id, "--text", "The office is in York.");

    var run = memory("history", id, "-o", "json");
    assertThat(run.exit()).as(run.err()).isZero();
    var items = run.json().get("items");
    assertThat(items.size()).isEqualTo(2);
    assertThat(items.get(0).get("content").asString()).isEqualTo("The office is in Leeds.");
    assertThat(items.get(1).get("content").asString()).isEqualTo("The office is in York.");
    var outcomes = new ArrayList<String>();
    items.get(0).get("decisions").forEach(d -> outcomes.add(d.get("outcome").asString()));
    assertThat(outcomes).containsExactly("ADMITTED", "RETIRED");
    assertThat(items.get(1).get("decisions").get(0).get("outcome").asString())
        .isEqualTo("ADMITTED");
    assertThat(lines(memory("history", id, "-o", "ndjson").out()))
        .allSatisfy(line -> assertThat(line.get("kind").asString()).isEqualTo("version"));
  }

  @Test
  void logIsTheJournalFilteredBySinceAndOutcome() {
    var id = remember("The office is in Leeds.").get("id").asString();
    memory("retract", id);

    var all = memory("log", "-o", "json");
    assertThat(all.exit()).as(all.err()).isZero();
    var outcomes = new ArrayList<String>();
    all.json().get("items").forEach(d -> outcomes.add(d.get("outcome").asString()));
    assertThat(outcomes).containsExactly("ADMITTED", "RETIRED");

    var retired = memory("log", "--outcome", "retired", "-o", "ndjson");
    assertThat(lines(retired.out())).hasSize(1);
    assertThat(lines(retired.out()).getFirst().get("kind").asString()).isEqualTo("decision");
    assertThat(memory("log", "--since", "2999-01-01", "-o", "json").json().get("items").size())
        .isZero();
    assertThat(memory("log", "--outcome", "bogus").exit()).isEqualTo(ExitCode.USAGE.code());
  }

  @Test
  void blameNamesTheWriterAuthorityAndWhatClosedEachVersion() {
    var id =
        memory(
                "--agent",
                "planner",
                "remember",
                "Ship Friday.",
                "--authority",
                "AGENT",
                "-o",
                "json")
            .json()
            .get("memory")
            .get("id")
            .asString();
    memory("update", id, "--text", "Ship Monday.");

    var run = memory("blame", id, "-o", "json");
    assertThat(run.exit()).as(run.err()).isZero();
    var first = run.json().get("items").get(0);
    assertThat(first.get("writer").asString()).isEqualTo("planner");
    assertThat(first.get("agent").asString()).isEqualTo("planner");
    assertThat(first.get("authority").asString()).isEqualTo("AGENT");
    assertThat(first.get("endedBy").get("reason").asString()).isEqualTo("SUPERSEDED");
    assertThat(first.get("endedBy").get("writerId").asString()).isEqualTo("jordan");
    var second = run.json().get("items").get(1);
    assertThat(second.get("authority").asString()).isEqualTo("HUMAN");
    assertThat(second.get("endedBy").isNull()).isTrue();
    assertThat(memory("blame", id).out()).contains("planner").contains("Ship Monday.");
  }

  // ---------------------------------------------------------------- refusals (exit 3)

  @Test
  void aWritePolicyRefusalExitsThreeAndStoresNothing() {
    var policy = Map.of("MEMORY_ADMISSION_MAY_ADMIT", "HUMAN");
    var refused = memory(policy, "remember", "From a hook.", "--authority", "HOOK", "-o", "json");
    assertThat(refused.exit()).isEqualTo(ExitCode.REFUSED.code());
    assertThat(refused.out()).isEmpty();
    assertThat(refused.errorJson().get("code").asString()).isEqualTo("REFUSED");
    assertThat(memory(policy, "list", "-o", "json").json().get("items").size()).isZero();

    var id =
        memory(policy, "remember", "From a person.", "-o", "json")
            .json()
            .get("memory")
            .get("id")
            .asString();
    var update = memory(policy, "update", id, "--text", "Edited by a hook.", "--authority", "HOOK");
    assertThat(update.exit()).isEqualTo(ExitCode.REFUSED.code());
  }

  /** #83 through the command line: another agent's private memory is refused on every id verb. */
  @Test
  void agentIsolationRefusesAnotherAgentsMemoryAndHidesItFromRecall() {
    var isolated = Map.of("MEMORY_ISOLATION_AGENT_PRIVATE", "true");
    var id =
        memory(isolated, "--agent", "planner", "remember", "Planner: ship Friday.", "-o", "json")
            .json()
            .get("memory")
            .get("id")
            .asString();

    for (var args :
        List.of(
            List.of("get", id),
            List.of("update", id, "--text", "Coder was here."),
            List.of("retract", id),
            List.of("history", id),
            List.of("blame", id))) {
      // #469 review (superseding #83's refusal): another agent's private memory answers exactly
      // as an id that was never stored, so the exit code and message tell it nothing.
      var missing = "mem-00000000-0000-0000-0000-000000000000";
      var all = new ArrayList<>(List.of("--agent", "coder"));
      all.addAll(args);
      var run = memory(isolated, all.toArray(String[]::new));
      var none = new ArrayList<>(List.of("--agent", "coder"));
      none.addAll(args.stream().map(a -> a.equals(id) ? missing : a).toList());
      var control = memory(isolated, none.toArray(String[]::new));
      assertThat(run.exit()).as(args + " " + run.err()).isEqualTo(control.exit()).isNotZero();
      assertThat(run.err().replace(id, "ID")).isEqualTo(control.err().replace(missing, "ID"));
    }
    var recall = memory(isolated, "--agent", "coder", "recall", "ship", "-o", "json");
    assertThat(recall.exit()).isZero();
    assertThat(recall.json().get("items").size()).isZero();
    var log = memory(isolated, "--agent", "coder", "log", "-o", "json");
    assertThat(log.json().get("items").toString()).doesNotContain(id);

    // The owner, and with isolation off any agent, reads it.
    assertThat(memory(isolated, "--agent", "planner", "get", id).exit()).isZero();
    assertThat(memory("--agent", "coder", "get", id).exit()).isZero();
  }

  // ---------------------------------------------------------------- usage (exit 2)

  @Test
  void invalidOptionsAreUsageErrorsBeforeAnythingIsWritten() {
    for (var args :
        List.of(
            List.of("remember", "x", "--valid-from", "yesterday"),
            List.of("remember", "x", "--subject", "s"),
            List.of("remember", "x", "--authority", "ROOT"),
            List.of("recall", "x", "-k", "0"),
            List.of("recall", "x", "--as-of", "soon"),
            List.of("get", "x", "--known-at", "never"),
            List.of("update", "x"),
            List.of("remember"))) {
      var run = memory(args.toArray(String[]::new));
      assertThat(run.exit()).as(args.toString()).isEqualTo(ExitCode.USAGE.code());
      assertThat(run.out()).as(args.toString()).isEmpty();
    }
    assertThat(Files.exists(store())).isFalse();
    assertThat(memory(Map.of("MEMORY_ISOLATION_AGENT_PRIVATE", "maybe"), "list").exit())
        .isEqualTo(ExitCode.USAGE.code());
    assertThat(memory(Map.of("MEMORY_ADMISSION_MAY_ADMIT", "ROOT"), "list").exit())
        .isEqualTo(ExitCode.USAGE.code());
  }

  @Test
  void anUnknownTypeIsAnErrorAsTheServerAnswersIt() {
    var run = memory("remember", "x", "-t", "no-such-type", "-o", "json");
    assertThat(run.exit()).isEqualTo(ExitCode.ERROR.code());
    assertThat(run.errorJson().get("message").asString()).contains("Unknown memory type");
  }

  @Test
  void configReportsTheEmbedderAndTheStorePolicy() {
    var run = memory(Map.of("MEMORY_ISOLATION_AGENT_PRIVATE", "true"), "config", "-o", "json");
    var reported = run.json().get("backend").get("reported");
    assertThat(reported.get("embedder").asString()).isEqualTo("stub (hashed words)");
    assertThat(reported.get("isolation").asString()).contains("agentPrivate=true");
    assertThat(reported.get("writePolicy").asString()).contains("admit=ALL");
  }
}
