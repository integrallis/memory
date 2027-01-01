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
import static org.junit.jupiter.api.Assumptions.abort;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.inference.ModelJarsEmbedder;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Every index {@code memory.server.index} offers answers recall like the exact scan (#200).
 *
 * <p>The server's default {@code vectors} index recalled 4 memories where {@code brute} recalled 2,
 * for the same store and query. The cause was the score scale: the vectors engine reports cosine as
 * {@code (1 + cos) / 2}, and the binding passed it through, so at the default similarity floor of 0
 * every orthogonal memory (0.5 on that scale) became a semantic candidate, and the 0.90
 * near-duplicate bound meant cosine 0.80. Ranking was untouched, which is why a recall@k comparison
 * never saw it.
 *
 * <p>Each route is built the way the server builds it ({@link MemoryServerConfig#installIndex}),
 * over every name in {@link MemoryServerConfig#INDEXES}, so a route added there that answers
 * differently fails here. Every fixture is small enough that an approximate index is exhaustive on
 * it, so the exact scan's answer is the only correct one: same admission decisions, at most k
 * results, the same set. Three embedders: the one-hot stub {@code CliParityTest} boots the server
 * with (the trigger), memory-cli's hashed bag of words, and a real model when its weights load.
 */
// Opens real weights: runs alone in realWeightsTest (memory-server/build.gradle.kts).
@Tag("real-weights")
class IndexRouteParityTest {

  private static final String TENANT = "acme";
  private static final MemoryScope SCOPE = MemoryScope.of(TENANT, "jordan");
  private static final Principal WHO = Principal.user("jordan", TENANT);
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant T1 = Instant.parse("2026-04-01T00:00:00Z");
  private static final String MODEL =
      "org.modeljars.huggingface:second-state.all-minilm-l6-v2-embedding-gguf.q4_k_m:2.0.0-q4_k_m.2";

  private static final List<String> MEMORIES =
      List.of(
          "The cafe opens at nine.",
          "The cafe serves oat milk lattes.",
          "The office is in Leeds.",
          "Jordan lives in York.",
          "The desk is by the window.",
          "Refunds are available within thirty days of purchase.",
          "Orders usually arrive five to seven business days after dispatch.",
          "Dana owns the release.",
          "The release ships on Friday.",
          "Parking is free after six.");

  /** Keyword hits, meaning-only hits, an exact memory text, and a query matching nothing. */
  private static final List<String> QUERIES =
      List.of(
          "cafe",
          "where is the office?",
          "The desk is by the window.",
          "how do I get my money back?",
          "when does the release ship?",
          "zebra quantum harmonica");

  private static final List<Integer> KS = List.of(1, 2, 3, 10);

  /** The one-hot stub CliParityTest and VectorsIndexTest boot the server with: 8 directions. */
  private static final Embedder ONE_HOT =
      new Embedder() {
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

  /** memory-cli's {@code CliRun.STUB_EMBEDDER}: words hashed into 32 dimensions. */
  private static final Embedder BAG_OF_WORDS =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var vector = new float[32];
          for (var word : text.toLowerCase(Locale.ROOT).split("\\W+")) {
            if (!word.isEmpty()) {
              vector[Math.floorMod(word.hashCode(), 32)] += 1;
            }
          }
          return vector;
        }

        @Override
        public int dimension() {
          return 32;
        }
      };

  private static ModelJarsEmbedder real;
  private static String realUnavailable;

  private static synchronized Embedder real() {
    if (real == null && realUnavailable == null) {
      try {
        real = ModelJarsEmbedder.open(MODEL);
      } catch (RuntimeException | LinkageError e) {
        realUnavailable = String.valueOf(e.getMessage());
      }
    }
    if (real == null) {
      // CI restores the model-weights cache and may download on a miss, so there a missing model
      // is a broken build, not a skip (as S3FloorRestoreTest treats a missing Docker).
      if (System.getenv("CI") != null) {
        throw new IllegalStateException(
            "CI must run the real-embedder fixture, and "
                + MODEL
                + " did not load: "
                + realUnavailable);
      }
      abort("embedding model unavailable, skipping the real-embedder fixture: " + realUnavailable);
    }
    return real;
  }

  @AfterAll
  static void closeModel() {
    if (real != null) {
      real.close();
    }
  }

  static Stream<Arguments> routes() {
    var fixtures =
        Map.<String, Supplier<Embedder>>of(
            "one-hot stub", () -> ONE_HOT,
            "bag-of-words stub", () -> BAG_OF_WORDS,
            "all-MiniLM-L6-v2", IndexRouteParityTest::real);
    return fixtures.entrySet().stream()
        .sorted(Map.Entry.comparingByKey())
        .flatMap(
            fixture ->
                MemoryServerConfig.INDEXES.stream()
                    .map(index -> Arguments.of(fixture.getKey(), fixture.getValue(), index)));
  }

  /** What one route did with the fixture: its admission decisions and every recall it answered. */
  private record Answers(List<String> decisions, Map<String, List<String>> recalls) {}

  private static Answers run(Embedder embedder, String index) {
    var builder = Memory.builder().embedder(embedder).clock(Clock.fixed(T1, ZoneOffset.UTC));
    MemoryServerConfig.installIndex(builder, index, embedder, null, false);
    try (var memory = builder.build()) {
      var decisions = new ArrayList<String>();
      for (var i = 0; i < MEMORIES.size(); i++) {
        var decision =
            memory.remember(
                WHO,
                MemoryRecord.create(
                    "m" + i,
                    SCOPE,
                    MemoryType.SEMANTIC,
                    MEMORIES.get(i),
                    Map.of(WriteAuthority.KEY, WriteAuthority.HUMAN.name()),
                    T0));
        decisions.add("m" + i + " " + decision.getClass().getSimpleName());
      }
      var recalls = new java.util.LinkedHashMap<String, List<String>>();
      for (var query : QUERIES) {
        for (var k : KS) {
          // touch=false: a recall must not move the next one's ranking (#128).
          var ids =
              memory.recall(WHO, SCOPE, query, k, MemoryFilter.any(), false).stream()
                  .map(MemoryRecord::id)
                  .toList();
          recalls.put(query + " @k=" + k, ids);
        }
      }
      return new Answers(decisions, recalls);
    }
  }

  @ParameterizedTest(name = "{0} on {2}")
  @MethodSource("routes")
  void everyIndexRouteAnswersLikeTheExactScan(
      String fixture, Supplier<Embedder> embedders, String index) {
    var embedder = embedders.get();
    var exact = run(embedder, "brute");
    var route = run(embedder, index);

    assertThat(route.decisions())
        .as("admission decisions on %s with the %s embedder", index, fixture)
        .isEqualTo(exact.decisions());
    route
        .recalls()
        .forEach(
            (question, ids) -> {
              var k = Integer.parseInt(question.substring(question.lastIndexOf('=') + 1));
              assertThat(ids)
                  .as("%s on %s: at most k", question, index)
                  .hasSizeLessThanOrEqualTo(k);
              assertThat(new HashSet<>(ids))
                  .as("%s on %s with the %s embedder, against brute", question, index, fixture)
                  .isEqualTo(new HashSet<>(exact.recalls().get(question)));
            });
  }

  @Test
  void theGuardCoversEveryIndexTheServerAccepts() {
    // A route the server accepts but this test never builds would be the silent gap #200 asks to
    // close; the switch in installIndex and this list must name the same routes.
    for (var index : MemoryServerConfig.INDEXES) {
      var builder = Memory.builder().embedder(ONE_HOT);
      MemoryServerConfig.installIndex(builder, index, ONE_HOT, null, false);
      builder.build().close();
    }
    assertThat(MemoryServerConfig.INDEXES).contains("brute", "vectors");
  }
}
