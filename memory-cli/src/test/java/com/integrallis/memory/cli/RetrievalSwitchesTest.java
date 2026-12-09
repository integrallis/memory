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

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.inference.Reranker;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;

/**
 * #468: fusion, the reranker, the difficulty gate and the intent gate, reached through the embedded
 * backend from a flag, an environment variable and a profile, each told apart by what recall
 * returns or whether the reranker was fetched and ran, never by reading the setting back alone.
 *
 * <p>The embedder is the facade's {@code RetrievalKnobsTest} falcon fixture, whose two channels
 * disagree: query "falcon" points at A semantically (cosine 1.0) and at B lexically ("falcon falcon
 * falcon"), so RRF puts A first and additive fusion puts B first. The reranker is a real {@link
 * Reranker} that reverses what it is given and counts its calls, served through a {@link
 * RerankerSource} that counts how often it is opened: the same seam the shipped cross-encoder is
 * fetched through, so "fetched only when rerank is on" is observable.
 */
class RetrievalSwitchesTest {

  static final String A =
      "Notes about the falcon and many other unrelated words written down today";
  static final String X = "Kestrel sighting near the river bank";
  static final String B = "falcon falcon falcon";
  static final String Z = "Owl at midnight";
  static final String FALCON = "falcon";
  static final String WHEN_FALCON = "When did the falcon arrive";

  /** Its nearest memory (Z) scores about 0.80, below a 0.9 gate: an uncertain query. */
  static final String WREN = "wren";

  /** The falcon fixture's vectors; anything else lands on one axis by its hash. */
  static final Embedder FALCONS =
      new Embedder() {
        private final Map<String, float[]> vectors =
            Map.of(
                FALCON, new float[] {1, 0, 0, 0},
                WHEN_FALCON, new float[] {1, 0, 0, 0},
                WREN, new float[] {0, 0.6f, 0, 0.8f},
                A, new float[] {1, 0, 0, 0},
                X, new float[] {0.8f, 0.6f, 0, 0},
                B, new float[] {0.6f, 0, 0.8f, 0},
                Z, new float[] {0.1f, 0, 0, 0.995f});

        @Override
        public float[] embed(String text) {
          var known = vectors.get(text);
          if (known != null) {
            return known.clone();
          }
          var vector = new float[4];
          vector[Math.floorMod(text.hashCode(), 4)] = 1;
          return vector;
        }

        @Override
        public int dimension() {
          return 4;
        }
      };

  /** Reverses what it is given, and counts its calls. */
  static final class Reversing implements Reranker {
    final AtomicInteger calls = new AtomicInteger();
    final AtomicInteger lastCandidates = new AtomicInteger();

    @Override
    public List<Integer> rerank(String query, List<String> documents) {
      calls.incrementAndGet();
      lastCandidates.set(documents.size());
      var order = new ArrayList<Integer>(documents.size());
      for (var i = documents.size() - 1; i >= 0; i--) {
        order.add(i);
      }
      return order;
    }
  }

  @TempDir Path home;

  private final Reversing reranker = new Reversing();
  private final AtomicInteger opens = new AtomicInteger();

  /** Keeps the order it is given, and counts its calls: the model {@link #OTHER_MODEL} names. */
  private final AtomicInteger otherCalls = new AtomicInteger();

  /** A second reranker model, served by this test's source instead of the reversing fixture. */
  static final String OTHER_MODEL = "modeljars:org.example:keeping-reranker:1.0.0";

  private RerankerSource source() {
    return new RerankerSource(
        "reversing fixture",
        () -> {
          opens.incrementAndGet();
          return reranker;
        },
        false,
        model -> {
          if (!model.equals(OTHER_MODEL)) {
            throw new IllegalStateException("this test serves no reranker " + model);
          }
          return RerankerSource.of(
              model,
              (query, documents) -> {
                otherCalls.incrementAndGet();
                var order = new ArrayList<Integer>();
                for (var i = 0; i < documents.size(); i++) {
                  order.add(i);
                }
                return order;
              });
        });
  }

  private CliRun memory(Map<String, String> env, String... args) {
    return CliRun.in(home, env, EmbedderSource.of("falcon fixture", FALCONS), source(), args);
  }

  private CliRun memory(String... args) {
    return memory(Map.of(), args);
  }

  @BeforeEach
  void seed() {
    for (var text : List.of(A, X, B, Z)) {
      assertThat(memory("remember", text, "-o", "json").exit()).as(text).isZero();
    }
  }

  private List<String> recall(Map<String, String> env, String... flagsThenQuery) {
    var args = new ArrayList<String>(List.of(flagsThenQuery));
    var query = args.removeLast();
    args.addAll(List.of("recall", query, "-k", "4", "-o", "json"));
    var run = memory(env, args.toArray(String[]::new));
    assertThat(run.exit()).as(run.err()).isZero();
    var contents = new ArrayList<String>();
    run.json().get("items").forEach(item -> contents.add(item.get("content").asString()));
    return contents;
  }

  private List<String> recall(String... flagsThenQuery) {
    return recall(Map.of(), flagsThenQuery);
  }

  private JsonNode config(Map<String, String> env, String... flags) {
    var args = new ArrayList<String>(List.of(flags));
    args.addAll(List.of("config", "--show-source", "-o", "json"));
    var run = memory(env, args.toArray(String[]::new));
    assertThat(run.exit()).as(run.err()).isZero();
    return run.json();
  }

  @Test
  void theDefaultsAreRrfWithNoRerankerAndNoGate() {
    var config = config(Map.of());
    var settings = config.get("settings");
    var sources = config.get("sources");
    assertThat(settings.get("retrieval.fusion").asString()).isEqualTo("rrf");
    assertThat(settings.get("rerank.enabled").asString()).isEqualTo("false");
    assertThat(settings.get("rerank.difficulty-gate").asString()).isEqualTo("0.0");
    assertThat(settings.get("retrieval.intent-gate").asString()).isEqualTo("off");
    for (var key :
        List.of(
            "retrieval.fusion",
            "rerank.enabled",
            "rerank.difficulty-gate",
            "retrieval.intent-gate")) {
      assertThat(sources.get(key).asString()).as(key).isEqualTo("default");
    }
    var reported = config.get("backend").get("reported");
    assertThat(reported.get("fusion").asString()).isEqualTo("rrf");
    assertThat(reported.get("rerank").asString()).isEqualTo("false");
    assertThat(reported.get("rerankDifficultyGate").asString()).isEmpty();
    assertThat(reported.get("intentGate").asString()).isEqualTo("off");

    assertThat(recall(FALCON).getFirst()).isEqualTo(A);
    assertThat(opens).as("the reranker is never fetched while rerank is off").hasValue(0);
    assertThat(reranker.calls).hasValue(0);
  }

  @Test
  void fusionFromAFlagAnEnvironmentVariableOrAProfileChangesWhichMemoryLeads() {
    assertThat(recall(FALCON).getFirst()).isEqualTo(A);
    assertThat(recall("--fusion", "additive", FALCON).getFirst()).isEqualTo(B);
    assertThat(recall(Map.of("MEMORY_RETRIEVAL_FUSION", "additive"), FALCON).getFirst())
        .isEqualTo(B);
    assertThat(memory("--fusion", "additive", "profile", "create", "additive").exit()).isZero();
    assertThat(recall("--profile", "additive", FALCON).getFirst()).isEqualTo(B);
    // A flag outranks the profile, as for every other setting.
    assertThat(recall("--profile", "additive", "--fusion", "rrf", FALCON).getFirst()).isEqualTo(A);
    assertThat(recall("--fusion", "adaptive", FALCON)).isNotEmpty();

    assertThat(config(Map.of(), "--fusion", "additive").get("sources").get("retrieval.fusion"))
        .hasToString("\"flag\"");
    assertThat(
            config(Map.of("MEMORY_RETRIEVAL_FUSION", "ADDITIVE"))
                .get("sources")
                .get("retrieval.fusion")
                .asString())
        .isEqualTo("env MEMORY_RETRIEVAL_FUSION");
    var fromProfile = config(Map.of(), "--profile", "additive");
    assertThat(fromProfile.get("settings").get("retrieval.fusion").asString())
        .isEqualTo("additive");
    assertThat(fromProfile.get("sources").get("retrieval.fusion").asString())
        .isEqualTo("profile additive");
    assertThat(fromProfile.get("backend").get("reported").get("fusion").asString())
        .isEqualTo("additive");
  }

  @Test
  void rerankFetchesTheRerankerOnFirstUseOnlyWhenOnAndReordersRecall() {
    var plain = recall(FALCON);
    assertThat(plain).hasSize(4);
    assertThat(opens).hasValue(0);

    var reranked = recall("--rerank", FALCON);
    assertThat(reranked).isEqualTo(plain.reversed());
    assertThat(opens).as("fetched once, on the first rerank").hasValue(1);
    assertThat(reranker.calls).hasValue(1);

    // A command that does not recall never fetches it, rerank on or not.
    assertThat(memory("--rerank", "list", "-o", "json").exit()).isZero();
    assertThat(opens).hasValue(1);

    // The flag outranks the environment both ways.
    assertThat(recall(Map.of("MEMORY_RERANK", "true"), FALCON)).isEqualTo(plain.reversed());
    assertThat(recall(Map.of("MEMORY_RERANK", "true"), "--rerank=false", FALCON)).isEqualTo(plain);
    assertThat(reranker.calls).hasValue(2);

    var reported = config(Map.of(), "--rerank").get("backend").get("reported");
    assertThat(reported.get("rerank").asString()).isEqualTo("true");
    // The model setting, as memory-server's /api/v1/config reports it (#626), not the fixture.
    assertThat(reported.get("rerankModel").asString())
        .isEqualTo("modeljars:" + RerankerSource.DEFAULT_COORDINATE);
    assertThat(reported.get("rerankOverFetch").asString()).isEqualTo("3");
    assertThat(config(Map.of()).get("backend").get("reported").get("rerankOverFetch").asString())
        .as("blank with the reranker off, as the server's")
        .isEmpty();
    assertThat(reported.get("rerankDifficultyGate").asString()).isEqualTo("0.0");
  }

  @Test
  void theDifficultyGateSkipsTheRerankerOnlyOnAConfidentQuery() {
    var plain = recall(FALCON);
    var gated = List.of("--rerank", "--rerank-difficulty-gate", "0.9");

    var confident = new ArrayList<>(gated);
    confident.add(FALCON);
    assertThat(recall(confident.toArray(String[]::new)))
        .as("A scores 1.0 against falcon, at or above the gate: no rerank")
        .isEqualTo(plain);
    assertThat(reranker.calls).hasValue(0);

    var uncertain = new ArrayList<>(gated);
    uncertain.add(WREN);
    recall(uncertain.toArray(String[]::new));
    assertThat(reranker.calls)
        .as("wren's best is about 0.80, under the gate: reranked")
        .hasValue(1);

    var fromEnv =
        recall(Map.of("MEMORY_RERANK", "on", "MEMORY_RERANK_DIFFICULTY_GATE", "0.9"), FALCON);
    assertThat(fromEnv).isEqualTo(plain);
    assertThat(reranker.calls).hasValue(1);
    assertThat(
            config(Map.of(), gated.toArray(String[]::new))
                .get("backend")
                .get("reported")
                .get("rerankDifficultyGate")
                .asString())
        .isEqualTo("0.9");
  }

  @Test
  void theIntentGateSkipsTheRerankerOnATemporalQuery() {
    var plain = recall(WHEN_FALCON);
    assertThat(recall("--rerank", "--intent-gate", "heuristic", WHEN_FALCON)).isEqualTo(plain);
    assertThat(reranker.calls).as("a temporal query skips the reranker").hasValue(0);

    recall("--rerank", "--intent-gate", "heuristic", FALCON);
    assertThat(reranker.calls).as("a general query is reranked").hasValue(1);

    recall(Map.of("MEMORY_RETRIEVAL_INTENT_GATE", "heuristic"), "--rerank", WHEN_FALCON);
    assertThat(reranker.calls).hasValue(1);
    // Without the gate the same temporal query is reranked.
    recall("--rerank", WHEN_FALCON);
    assertThat(reranker.calls).hasValue(2);

    assertThat(
            config(Map.of(), "--rerank", "--intent-gate", "HEURISTIC")
                .get("backend")
                .get("reported")
                .get("intentGate")
                .asString())
        .isEqualTo("heuristic");
  }

  @Test
  void theServersRulesAreUsageErrorsNamingTheSetting() {
    record Refused(Map<String, String> env, List<String> flags, List<String> named) {}
    var cases =
        List.of(
            new Refused(
                Map.of(),
                List.of("--rerank-difficulty-gate", "0.5"),
                List.of("rerank.difficulty-gate", "--rerank-difficulty-gate", "rerank.enabled")),
            new Refused(
                Map.of("MEMORY_RERANK_DIFFICULTY_GATE", "0.5"),
                List.of(),
                List.of(
                    "rerank.difficulty-gate", "MEMORY_RERANK_DIFFICULTY_GATE", "rerank.enabled")),
            new Refused(
                Map.of(),
                List.of("--intent-gate", "heuristic"),
                List.of("retrieval.intent-gate", "--intent-gate", "rerank.enabled")),
            new Refused(
                Map.of(),
                List.of("--rerank", "--intent-gate", "model"),
                List.of("retrieval.intent-gate", "model")),
            new Refused(
                Map.of(), List.of("--intent-gate", "sometimes"), List.of("retrieval.intent-gate")),
            new Refused(Map.of(), List.of("--fusion", "bogus"), List.of("retrieval.fusion", "rrf")),
            new Refused(
                Map.of(),
                List.of("--rerank", "--rerank-difficulty-gate", "1.5"),
                List.of("rerank.difficulty-gate", "[0, 1]")),
            new Refused(
                Map.of(),
                List.of("--rerank", "--rerank-difficulty-gate", "high"),
                List.of("rerank.difficulty-gate")),
            new Refused(
                Map.of("MEMORY_RERANK", "maybe"),
                List.of(),
                List.of("rerank.enabled", "MEMORY_RERANK")));
    var fresh = home.resolve("fresh-store");
    for (var refused : cases) {
      var args = new ArrayList<String>(List.of("--store", fresh.toString()));
      args.addAll(refused.flags());
      args.addAll(List.of("recall", FALCON, "-o", "json"));
      var run = memory(refused.env(), args.toArray(String[]::new));
      assertThat(run.exit()).as(refused.toString() + " " + run.err()).isEqualTo(2);
      for (var name : refused.named()) {
        assertThat(run.errorJson().toString()).as(refused.toString()).contains(name);
      }
    }
    assertThat(fresh).as("refused before the store is opened").doesNotExist();
    assertThat(Files.exists(fresh)).isFalse();
    assertThat(opens).hasValue(0);
  }

  /**
   * #626 item 5, owner decision 2026-12-08: an invalid retrieval setting refuses only the commands
   * that recall (recall, recall --explain, task begin --context, mcp). Every other command runs,
   * and {@code config} reports the setting under {@code invalid}, naming the variable and why,
   * instead of failing. Before, {@code MEMORY_RERANK_DIFFICULTY_GATE=0.5} without rerank made
   * {@code list} and {@code config --local} exit 2.
   */
  @Test
  void anInvalidRetrievalVariableRefusesOnlyTheCommandsThatRecall() {
    record Invalid(String key, String variable, String value, String why) {}
    var cases =
        List.of(
            new Invalid(
                "rerank.difficulty-gate", "MEMORY_RERANK_DIFFICULTY_GATE", "0.5", "rerank.enabled"),
            new Invalid(
                "rerank.difficulty-gate", "MEMORY_RERANK_DIFFICULTY_GATE", "high", "[0, 1]"),
            new Invalid("rerank.enabled", "MEMORY_RERANK", "maybe", "true or false"),
            new Invalid("retrieval.fusion", "MEMORY_RETRIEVAL_FUSION", "bogus", "rrf"),
            new Invalid("retrieval.intent-gate", "MEMORY_RETRIEVAL_INTENT_GATE", "model", "model"),
            new Invalid(
                "retrieval.intent-gate", "MEMORY_RETRIEVAL_INTENT_GATE", "heuristic", "rerank"),
            new Invalid("rerank.over-fetch", "MEMORY_RERANK_OVERFETCH", "lots", "integer"),
            new Invalid("rerank.model", "MEMORY_RERANK_MODEL", "gpt-4o-mini", "names no provider"),
            new Invalid("rerank.model", "MEMORY_RERANK_MODEL", "acme:ranker", "unknown provider"));
    for (var invalid : cases) {
      var env = Map.of(invalid.variable(), invalid.value());
      for (var command :
          List.of(
              List.of("list", "-o", "json"),
              List.of("schema"),
              List.of("config", "--local", "-o", "json"),
              List.of("remember", "Kestrels hover.", "-o", "json"),
              // A scoped forget without --query selects without recalling.
              List.of("forget", "--type", "episodic", "-o", "json"))) {
        var run = memory(env, command.toArray(String[]::new));
        assertThat(run.exit()).as(invalid + " " + command + " " + run.err()).isZero();
      }
      for (var command :
          List.of(
              List.of("recall", FALCON, "-o", "json"),
              List.of("recall", FALCON, "--explain", "-o", "json"),
              List.of("task", "begin", "--context", FALCON, "-o", "json"),
              // Review of #671: --query recalls, and an --apply previews first.
              List.of("forget", "--query", FALCON, "-o", "json"),
              List.of(
                  "forget", "--query", FALCON, "--apply", "--expect-state", "any", "-o", "json"),
              List.of("mcp"))) {
        var run = memory(env, command.toArray(String[]::new));
        assertThat(run.exit()).as(invalid + " " + command + " " + run.err()).isEqualTo(2);
        assertThat(run.err())
            .as(invalid + " " + command)
            .contains(invalid.key())
            .contains(invalid.variable())
            .contains(invalid.why());
      }
      var config = config(env);
      var reported = config.get("invalid").get(invalid.key()).asString();
      assertThat(reported)
          .as(invalid.toString())
          .contains(invalid.variable())
          .contains(invalid.why());
      assertThat(config.get("settings").get(invalid.key()).asString())
          .as("the value as given")
          .isEqualTo(invalid.value());
    }
    assertThat(opens).as("the reranker is never opened").hasValue(0);
    // Valid settings report nothing invalid.
    assertThat(config(Map.of()).has("invalid")).isFalse();
  }

  /**
   * #626 item 6, owner decision 2026-12-08: {@code MEMORY_RERANK_OVERFETCH} (profile key {@code
   * rerank.over-fetch}) sets how many candidates per result the reranker orders, as memory-server's
   * {@code memory.server.rerank.over-fetch} does, default 3. Observed through what the reranker is
   * given and what recall returns: the reversing fixture puts the last of the N candidates first.
   */
  @Test
  void theOverFetchVariableSetsHowManyCandidatesTheRerankerOrders() {
    var plain = recall(FALCON);
    // From 2: a single candidate leaves the reranker nothing to order, so it is not called.
    for (var overFetch : List.of(2, 3, 4)) {
      var env =
          overFetch == 3
              ? Map.<String, String>of()
              : Map.of("MEMORY_RERANK_OVERFETCH", String.valueOf(overFetch));
      var run = memory(env, "--rerank", "recall", FALCON, "-k", "1", "-o", "json");
      assertThat(run.exit()).as(run.err()).isZero();
      assertThat(reranker.lastCandidates).as("over-fetch " + overFetch).hasValue(overFetch);
      assertThat(run.json().get("items").get(0).get("content").asString())
          .as("over-fetch " + overFetch)
          .isEqualTo(plain.get(overFetch - 1));
    }
    // Spring's integer binding, which the server's @Value uses: whitespace trimmed, hex accepted.
    assertThat(
            memory(
                    Map.of("MEMORY_RERANK_OVERFETCH", " 0x2 "),
                    "--rerank",
                    "recall",
                    FALCON,
                    "-k",
                    "1")
                .exit())
        .isZero();
    assertThat(reranker.lastCandidates).hasValue(2);

    var config = config(Map.of("MEMORY_RERANK_OVERFETCH", "2"), "--rerank");
    assertThat(config.get("settings").get("rerank.over-fetch").asString()).isEqualTo("2");
    assertThat(config.get("sources").get("rerank.over-fetch").asString())
        .isEqualTo("env MEMORY_RERANK_OVERFETCH");
    assertThat(config.get("backend").get("reported").get("rerankOverFetch").asString())
        .isEqualTo("2");

    // Below 1 is refused with the reranker on (the store refuses it), and only by recall.
    var zero = Map.of("MEMORY_RERANK_OVERFETCH", "0");
    assertThat(memory(zero, "--rerank", "list", "-o", "json").exit()).isZero();
    var refused = memory(zero, "--rerank", "recall", FALCON, "-o", "json");
    assertThat(refused.exit()).isEqualTo(2);
    assertThat(refused.err()).contains("rerank.over-fetch").contains("MEMORY_RERANK_OVERFETCH");
    // With the reranker off the server never applies it, so 0 is no refusal there.
    assertThat(memory(zero, "recall", FALCON, "-o", "json").exit()).isZero();
  }

  /**
   * #626 item 6: {@code MEMORY_RERANK_MODEL} (profile key {@code rerank.model}) selects the
   * reranker, as memory-server's {@code memory.server.rerank.model} does: unset, the shipped
   * cross-encoder (here the reversing fixture); set, the model it names (here one that keeps the
   * order). Observed through which reranker ran and what recall returns. A hosted model is refused
   * in embedded mode: the CLI reranks in process only.
   */
  @Test
  void theModelVariableSelectsTheReranker() {
    var plain = recall(FALCON);
    var other = Map.of("MEMORY_RERANK_MODEL", OTHER_MODEL);

    assertThat(recall(other, "--rerank", FALCON)).isEqualTo(plain);
    assertThat(otherCalls).hasValue(1);
    assertThat(reranker.calls).as("the default model never ran").hasValue(0);
    assertThat(recall("--rerank", FALCON)).isEqualTo(plain.reversed());
    assertThat(reranker.calls).hasValue(1);
    assertThat(otherCalls).hasValue(1);

    var config = config(other, "--rerank");
    assertThat(config.get("settings").get("rerank.model").asString()).isEqualTo(OTHER_MODEL);
    assertThat(config.get("sources").get("rerank.model").asString())
        .isEqualTo("env MEMORY_RERANK_MODEL");
    assertThat(config.get("backend").get("reported").get("rerankModel").asString())
        .isEqualTo(OTHER_MODEL);
    assertThat(config(Map.of()).get("settings").get("rerank.model").asString())
        .isEqualTo("modeljars:" + RerankerSource.DEFAULT_COORDINATE);

    var hosted = Map.of("MEMORY_RERANK_MODEL", "openai:gpt-4o-mini-2024-07-18");
    assertThat(memory(hosted, "--rerank", "list", "-o", "json").exit()).isZero();
    var refused = memory(hosted, "--rerank", "recall", FALCON, "-o", "json");
    assertThat(refused.exit()).isEqualTo(2);
    assertThat(refused.err()).contains("rerank.model").contains("MEMORY_RERANK_MODEL");
    assertThat(memory(hosted, "recall", FALCON, "-o", "json").exit())
        .as("never used with the reranker off")
        .isZero();
  }

  /** #626 item 5 in remote mode: the same split, before the server is contacted. */
  @Test
  void anInvalidRetrievalVariableRefusesOnlyRecallInRemoteMode() {
    var env = Map.of("MEMORY_RERANK_DIFFICULTY_GATE", "high");
    var server = List.of("--server", "http://127.0.0.1:9");
    var local = new ArrayList<String>(server);
    local.addAll(List.of("config", "--local", "-o", "json"));
    var config = memory(env, local.toArray(String[]::new));
    assertThat(config.exit()).as(config.err()).isZero();
    assertThat(config.json().get("invalid").get("rerank.difficulty-gate").asString())
        .contains("MEMORY_RERANK_DIFFICULTY_GATE");

    // Each recall entry point of the remote backend refuses before reaching the (unreachable)
    // server: a missing guard shows as exit 1, the connection failure, instead of 2.
    for (var command :
        List.of(
            List.of("recall", FALCON, "-o", "json"),
            List.of("recall", FALCON, "--explain", "-o", "json"),
            List.of("task", "begin", "--context", FALCON, "-o", "json"),
            List.of("forget", "--query", FALCON, "-o", "json"))) {
      var args = new ArrayList<String>(server);
      args.addAll(command);
      var refused = memory(env, args.toArray(String[]::new));
      assertThat(refused.exit()).as(command + " " + refused.err()).isEqualTo(2);
      assertThat(refused.err())
          .as(command.toString())
          .contains("rerank.difficulty-gate")
          .contains("MEMORY_RERANK_DIFFICULTY_GATE");
    }
  }

  /**
   * The flag takes the boolean spellings the environment variable and memory-server take (review of
   * #616): on/off, yes/no, 1/0 after {@code =}; apart from the flag only true/false, so a query
   * following {@code --rerank} is never read as its value.
   */
  @Test
  void theRerankFlagTakesTheServersBooleanSpellings() {
    var plain = recall(FALCON);
    for (var on : List.of("--rerank=on", "--rerank=YES", "--rerank=1", "--rerank=true")) {
      assertThat(recall(on, FALCON)).as(on).isEqualTo(plain.reversed());
    }
    assertThat(reranker.calls).hasValue(4);
    for (var off : List.of("--rerank=off", "--rerank=no", "--rerank=0")) {
      assertThat(recall(Map.of("MEMORY_RERANK", "yes"), off, FALCON)).as(off).isEqualTo(plain);
    }
    assertThat(reranker.calls).hasValue(4);
    var run = memory("recall", "--rerank", "false", FALCON, "-k", "4", "-o", "json");
    assertThat(run.exit()).as(run.err()).isZero();
    assertThat(reranker.calls).hasValue(4);

    // A parse error: reported before -o is read, so in the human format.
    var refused = memory("--rerank=maybe", "recall", FALCON, "-o", "json");
    assertThat(refused.exit()).isEqualTo(2);
    assertThat(refused.err()).contains("rerank.enabled").contains("--rerank").contains("maybe");
  }

  /**
   * A boolean spelling picocli does not take as an optional value (on/off, yes/no, 1/0) after a
   * bare {@code --rerank} is refused, naming {@code --rerank=VALUE}, rather than read as the query
   * with rerank on (#626 item 1: {@code recall --rerank no} exited 0 with the reranker on, and
   * {@code --rerank on QUERY} said only "Unmatched argument"). Before the root command and after
   * the subcommand alike; nothing is opened.
   */
  @Test
  void aSpaceSeparatedRerankValueIsRefusedNotReadAsTheQuery() {
    for (var value : List.of("no", "off", "0", "yes", "on", "1", "No", "ON")) {
      for (var args :
          List.of(
              List.of("recall", "--rerank", value, "-o", "json"),
              List.of("recall", "--rerank", value, FALCON, "-o", "json"),
              List.of("--rerank", value, "recall", FALCON, "-o", "json"))) {
        var run = memory(args.toArray(String[]::new));
        assertThat(run.exit()).as(args + " " + run.out() + run.err()).isEqualTo(2);
        assertThat(run.err()).as(args.toString()).contains("--rerank=" + value);
      }
    }
    // A padded true/false (a value read from a file or a CRLF script) is not taken by picocli as
    // the flag's value either, so it is refused too rather than read as the query (review of #639).
    for (var value : List.of(" false", "false ", "false\r", "TRUE\r")) {
      var run = memory("recall", "--rerank", value, "-o", "json");
      assertThat(run.exit()).as("[" + value + "] " + run.out() + run.err()).isEqualTo(2);
      assertThat(run.err()).as("[" + value + "]").contains("--rerank=" + value);
    }
    // Before the subcommand there is no query: the refusal does not claim one.
    var beforeCommand = memory("--rerank", "no", "config", "-o", "json");
    assertThat(beforeCommand.exit()).isEqualTo(2);
    assertThat(beforeCommand.err()).contains("--rerank=no").doesNotContain("query");
    assertThat(opens).as("the reranker is never opened").hasValue(0);
    assertThat(reranker.calls).hasValue(0);

    // What the flag still takes: a space-separated true/false, and a query after a bare --rerank.
    var plain = recall(FALCON);
    assertThat(recall("--rerank", "true", FALCON)).isEqualTo(plain.reversed());
    assertThat(recall("--rerank", FALCON)).isEqualTo(plain.reversed());
    var run = memory("recall", FALCON, "--rerank", "-k", "4", "-o", "json");
    assertThat(run.exit()).as(run.err()).isZero();
    assertThat(reranker.calls).hasValue(3);
  }

  /**
   * In the native image --rerank is refused with its reason, exit 1, before the store opens, rather
   * than crashing at the first rerank (review of #616; the native smoke runs the binary itself).
   * The property is the one a GraalVM image sets at run time.
   */
  @Test
  void theNativeImageRefusesRerankWithItsReason() {
    var property = "org.graalvm.nativeimage.imagecode";
    var previous = System.getProperty(property);
    System.setProperty(property, "runtime");
    try {
      var refused = memory("--rerank", "recall", FALCON, "-o", "json");
      assertThat(refused.exit()).isEqualTo(1);
      assertThat(refused.errorJson().toString())
          .contains("rerank.enabled")
          .contains("the native memory binary cannot rerank");
      assertThat(opens).hasValue(0);
      assertThat(recall(FALCON)).as("recall without --rerank still runs").isNotEmpty();
      // #626 item 5: MEMORY_RERANK=true refuses only recall; config names the variable.
      var env = Map.of("MEMORY_RERANK", "true");
      assertThat(memory(env, "list", "-o", "json").exit()).isZero();
      var config = config(env);
      assertThat(config.get("invalid").get("rerank.enabled").asString())
          .contains("MEMORY_RERANK")
          .contains("the native memory binary cannot rerank")
          .contains("unset MEMORY_RERANK");
      var envRefused = memory(env, "recall", FALCON, "-o", "json");
      assertThat(envRefused.exit()).isEqualTo(1);
      assertThat(envRefused.err()).contains("MEMORY_RERANK").contains("unset MEMORY_RERANK");
    } finally {
      if (previous == null) {
        System.clearProperty(property);
      } else {
        System.setProperty(property, previous);
      }
    }
  }
}
