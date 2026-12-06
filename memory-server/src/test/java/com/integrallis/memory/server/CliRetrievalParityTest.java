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
import com.integrallis.memory.api.inference.Reranker;
import com.integrallis.memory.cli.CliEnvironment;
import com.integrallis.memory.cli.EmbedderSource;
import com.integrallis.memory.cli.MemoryCli;
import com.integrallis.memory.cli.RerankerSource;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * #468 parity: a server booted with additive fusion, the reranker, a 0.9 difficulty gate and the
 * heuristic intent gate, and the CLI's embedded backend given the same four settings through the
 * environment variables memory-server reads, answer the same recalls in the same order, and the
 * reranker runs or is skipped on the same queries in both. Both modes embed with this server's
 * embedder bean and rerank with its reranker bean, a real reranker that reverses what it is given.
 *
 * <p>The remote side runs with the same variables set, which match this server, so it passes the
 * retrieval check silently; {@code CliParityTest} covers the refusal of a contradicting one.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@TestPropertySource(
    properties = {
      "memory.server.retrieval.fusion=additive",
      "memory.server.rerank.enabled=true",
      "memory.server.rerank.difficulty-gate=0.9",
      "memory.server.retrieval.intent-gate=heuristic"
    })
class CliRetrievalParityTest {

  static final String A =
      "Notes about the falcon and many other unrelated words written down today";
  static final String X = "Kestrel sighting near the river bank";
  static final String B = "falcon falcon falcon";
  static final String Z = "Owl at midnight";

  /** The four settings, as the environment variables memory-server and the CLI both read. */
  static final Map<String, String> SETTINGS =
      Map.of(
          "MEMORY_RETRIEVAL_FUSION", "additive",
          "MEMORY_RERANK", "true",
          "MEMORY_RERANK_DIFFICULTY_GATE", "0.9",
          "MEMORY_RETRIEVAL_INTENT_GATE", "heuristic");

  /**
   * Twelve more memories, so the corpus (16) is larger than what one recall hands the reranker (k 4
   * times the over-fetch 3, 12): a mode that over-fetched a different number would rerank a
   * different pool, and the reversing reranker would then return different memories.
   */
  static final List<String> FILLERS =
      java.util.stream.IntStream.rangeClosed(1, 12)
          .mapToObj(i -> "Field note number " + i + " about the weather")
          .toList();

  static final int DIMENSION = 4 + 12;

  static float[] padded(float... head) {
    return java.util.Arrays.copyOf(head, DIMENSION);
  }

  /** Counts the reranker's calls across both modes. */
  static final AtomicInteger CALLS = new AtomicInteger();

  @TestConfiguration
  static class Fixtures {
    /** The facade's falcon fixture (RetrievalKnobsTest): the two channels disagree on "falcon". */
    @Bean
    Embedder embedder() {
      var vectors = new java.util.HashMap<String, float[]>();
      vectors.put("falcon", padded(1, 0, 0, 0));
      vectors.put("When did the wren arrive", padded(0, 0.6f, 0, 0.8f));
      vectors.put("wren", padded(0, 0.6f, 0, 0.8f));
      vectors.put(A, padded(1, 0, 0, 0));
      vectors.put(X, padded(0.8f, 0.6f, 0, 0));
      vectors.put(B, padded(0.6f, 0, 0.8f, 0));
      vectors.put(Z, padded(0.1f, 0, 0, 0.995f));
      // Each filler on an axis of its own, with a distinct small share of wren's: every one is a
      // wren candidate, ranked below Z and X, and no two are near-duplicates of each other.
      for (var i = 0; i < FILLERS.size(); i++) {
        var vector = new float[DIMENSION];
        vector[4 + i] = 1;
        vector[3] = 0.05f * (i + 1);
        vectors.put(FILLERS.get(i), vector);
      }
      return new Embedder() {
        @Override
        public float[] embed(String text) {
          var known = vectors.get(text);
          if (known != null) {
            return known.clone();
          }
          var vector = new float[DIMENSION];
          vector[Math.floorMod(text.hashCode(), 4)] = 1;
          return vector;
        }

        @Override
        public int dimension() {
          return DIMENSION;
        }
      };
    }

    @Bean
    Reranker reranker() {
      return (query, documents) -> {
        CALLS.incrementAndGet();
        var order = new ArrayList<Integer>(documents.size());
        for (var i = documents.size() - 1; i >= 0; i--) {
          order.add(i);
        }
        return order;
      };
    }
  }

  private static final JsonMapper JSON = JsonMapper.builder().build();

  @LocalServerPort int port;

  @org.springframework.beans.factory.annotation.Value("${memory.server.token}")
  String token;

  @Autowired Embedder embedder;
  @Autowired Reranker reranker;

  @TempDir Path temp;

  private record Run(int exit, String out, String err) {}

  private Run run(List<String> args) {
    var out = new ByteArrayOutputStream();
    var err = new ByteArrayOutputStream();
    int exit;
    try (var outStream = new PrintStream(out, true, StandardCharsets.UTF_8);
        var errStream = new PrintStream(err, true, StandardCharsets.UTF_8)) {
      var variables = new HashMap<String, String>(SETTINGS);
      variables.put("MEMORY_HOME", temp.resolve("home").toString());
      variables.put("MEMORY_TOKEN", token);
      var env =
          new CliEnvironment(
              variables,
              temp,
              "jordan",
              outStream,
              errStream,
              EmbedderSource.of("the server's embedder", embedder),
              RerankerSource.of("the server's reranker", reranker));
      exit = MemoryCli.run(env, args.toArray(String[]::new));
    }
    return new Run(
        exit, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
  }

  private Run run(List<String> backend, String... args) {
    var all = new ArrayList<>(backend);
    all.addAll(List.of(args));
    return run(all);
  }

  private List<String> recall(List<String> backend, String query) {
    var run = run(backend, "recall", query, "-k", "4", "-o", "json");
    assertThat(run.exit()).as(run.err()).isZero();
    var contents = new ArrayList<String>();
    JSON.readTree(run.out()).get("items").forEach(i -> contents.add(i.get("content").asString()));
    return contents;
  }

  private JsonNode serverConfig() {
    var remote = run(remote(), "config", "-o", "json");
    assertThat(remote.exit()).as(remote.err()).isZero();
    return JSON.readTree(remote.out()).get("backend").get("reported");
  }

  private List<String> remote() {
    return List.of("--server", "http://127.0.0.1:" + port, "--user", "parity");
  }

  @Test
  void bothModesRecallTheSameAndRerankOnTheSameQueries() {
    var embedded = List.of("--store", temp.resolve("store").toString(), "--user", "parity");
    for (var mode : List.of(embedded, remote())) {
      var corpus = new ArrayList<>(List.of(A, X, B, Z));
      corpus.addAll(FILLERS);
      for (var text : corpus) {
        var written = run(mode, "remember", text, "-o", "json");
        assertThat(written.exit()).as(written.err()).isZero();
      }
    }
    var before = serverConfig();
    assertThat(before.get("fusion").asString()).isEqualTo("additive");
    assertThat(before.get("intentGate").asString()).isEqualTo("heuristic");

    // Each query: what it recalls in both modes, and whether the reranker ran in each.
    for (var query : List.of("falcon", "wren", "When did the wren arrive")) {
      var calls = CALLS.get();
      var fromEmbedded = recall(embedded, query);
      var embeddedReranked = CALLS.get() - calls;
      calls = CALLS.get();
      var fromRemote = recall(remote(), query);
      var remoteReranked = CALLS.get() - calls;
      assertThat(fromEmbedded).as(query).isNotEmpty().isEqualTo(fromRemote);
      assertThat(embeddedReranked).as(query).isEqualTo(remoteReranked);
    }

    var after = serverConfig();
    // falcon: confident (A at 1.0), skipped by the difficulty gate; wren: uncertain (about 0.80),
    // reranked; the temporal wren query: as uncertain, so past the difficulty gate (which the
    // engine checks first), and skipped by the intent gate. The embedded side made the same calls
    // (asserted above).
    assertThat(delta(before, after, "rerankSkippedByGate")).isEqualTo(1);
    assertThat(delta(before, after, "rerankRuns")).isEqualTo(1);
    assertThat(delta(before, after, "rerankSkippedByIntent")).isEqualTo(1);

    var embeddedConfig = run(embedded, "config", "-o", "json");
    var reported = JSON.readTree(embeddedConfig.out()).get("backend").get("reported");
    for (var key : List.of("fusion", "rerank", "rerankDifficultyGate", "intentGate")) {
      assertThat(reported.get(key).asString()).as(key).isEqualTo(after.get(key).asString());
    }
  }

  private static long delta(JsonNode before, JsonNode after, String key) {
    return Long.parseLong(after.get(key).asString()) - Long.parseLong(before.get(key).asString());
  }
}
