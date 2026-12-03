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
package com.integrallis.memory.facade;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.inference.Reranker;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.query.FusionType;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.core.inference.HeuristicIntentClassifier;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * The three retrieval knobs that existed only inside the engine (fusion #71/#12, the difficulty
 * gate #289, the intent gate #391), reached the way an application reaches them: through {@link
 * Memory#builder()}. Each test tells the switch's two positions apart by what recall returns or
 * whether the reranker ran, not by reading the setting back.
 */
class RetrievalKnobsTest {

  /** A scope whose two channels disagree in rank and in score gap (see {@link #FALCON}). */
  static final MemoryScope FALCONS = MemoryScope.of("acme", "falcons");

  /** A scope where semantic retrieval is decisive and the lexical channel is flat. */
  static final MemoryScope HERONS = MemoryScope.of("acme", "herons");

  private static final Principal FALCON_READER = Principal.user("falcons", "acme");
  private static final Principal HERON_READER = Principal.user("herons", "acme");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");

  // The falcon fixture. Query "falcon" points along axis 0.
  //   semantic: A 1.0, X 0.8, B 0.6, Z 0.1        lexical (BM25 on "falcon"): B, A
  //   RRF k=1:  A = 1/2 + 1/3 = 0.83, B = 1/4 + 1/2 = 0.75            -> A first
  //   additive: A = 1 + 0 = 1.0,      B = 0.56 + 1 = 1.56             -> B first
  static final String A =
      "Notes about the falcon and many other unrelated words written down today";
  static final String X = "Kestrel sighting near the river bank";
  static final String B = "falcon falcon falcon";
  static final String Z = "Owl at midnight";
  static final String FALCON = "falcon";
  static final String WHEN_FALCON = "When did the falcon arrive";

  /** Its nearest memory scores 0.80, below a 0.9 gate: an uncertain query. */
  static final String WREN = "wren";

  // The heron fixture. Query "heron" points along axis 1.
  //   semantic: P 1.0, Q 0.1, R 0.05 (one clear winner)   lexical: Q = R (tie), P lowest
  //   additive: P = 1 + 0 = 1.0, Q = 0.05 + 1 = 1.05                  -> Q first
  //   adaptive: lexical weight (top - second)/range = 0, so semantic orders it -> P first; the
  //             zero-weight channel's candidates still come back, ranked after it (all three)
  static final String P = "a heron note tucked among many other words in a long sentence here";
  static final String Q = "heron heron marsh";
  static final String R = "heron heron lake";
  static final String HERON = "heron";

  static final Embedder EMBEDDER =
      new Embedder() {
        private final Map<String, float[]> vectors =
            Map.ofEntries(
                Map.entry(FALCON, new float[] {1, 0, 0, 0}),
                Map.entry(WHEN_FALCON, new float[] {1, 0, 0, 0}),
                Map.entry(WREN, new float[] {0, 0.6f, 0, 0.8f}),
                Map.entry(A, new float[] {1, 0, 0, 0}),
                Map.entry(X, new float[] {0.8f, 0.6f, 0, 0}),
                Map.entry(B, new float[] {0.6f, 0, 0.8f, 0}),
                Map.entry(Z, new float[] {0.1f, 0, 0, 0.995f}),
                Map.entry(HERON, new float[] {0, 1, 0, 0}),
                Map.entry("zebra", new float[] {1, 0, 0, 0}),
                Map.entry("Notes on stripes and grazing", new float[] {0.9f, 0.4359f, 0, 0}),
                Map.entry("Horse care for the winter", new float[] {0.5f, 0.866f, 0, 0}),
                Map.entry("zebra crossing", new float[] {0, 0, 1, 0}),
                Map.entry("zebra herd", new float[] {0, 0, 0, 1}),
                Map.entry("release notes location", new float[] {0, 0, 0, 1}),
                Map.entry("Planner draft one", new float[] {0.66f, 0, 0, 0.75f}),
                Map.entry("Planner draft two", new float[] {-0.66f, 0, 0, 0.75f}),
                Map.entry("Planner draft three", new float[] {0, 0.66f, 0, 0.75f}),
                Map.entry("Planner draft four", new float[] {0, -0.66f, 0, 0.75f}),
                Map.entry("Planner draft five", new float[] {0, 0, 0.66f, 0.75f}),
                Map.entry("Planner draft six", new float[] {0, 0, -0.66f, 0.75f}),
                Map.entry("Coder memo one", new float[] {0.4619f, 0.4619f, 0.4619f, 0.6f}),
                Map.entry("Coder memo two", new float[] {0.5f, -0.5f, 0.5f, 0.5f}),
                Map.entry("Coder memo three", new float[] {-0.5292f, 0.5292f, 0.5292f, 0.4f}),
                Map.entry(P, new float[] {0, 1, 0, 0}),
                Map.entry(Q, new float[] {0, 0.1f, 0.995f, 0}),
                Map.entry(R, new float[] {0, 0.05f, 0, 0.9987f}));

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

  /** A real reranker that reverses what it is given and counts its calls. */
  static class ReversingReranker implements Reranker {
    final AtomicInteger calls = new AtomicInteger();

    @Override
    public List<Integer> rerank(String query, List<String> documents) {
      calls.incrementAndGet();
      var order = new ArrayList<Integer>(documents.size());
      for (var i = documents.size() - 1; i >= 0; i--) {
        order.add(i);
      }
      return order;
    }
  }

  private static RetrievalSettings plain() {
    // Recency off so the fused order is what returns; every record is stored at T0 anyway.
    return RetrievalSettings.defaults().withoutRecency();
  }

  private static Memory seeded(Memory memory) {
    var falcons = Map.of("A", A, "X", X, "B", B, "Z", Z);
    falcons.forEach(
        (id, text) ->
            memory.remember(
                FALCON_READER,
                MemoryRecord.create(
                    id, FALCONS, "semantic", text, Map.of("authority", "AGENT"), T0)));
    var herons = Map.of("P", P, "Q", Q, "R", R);
    herons.forEach(
        (id, text) ->
            memory.remember(
                HERON_READER,
                MemoryRecord.create(
                    id, HERONS, "semantic", text, Map.of("authority", "AGENT"), T0)));
    return memory;
  }

  private static String top(Memory memory, Principal who, MemoryScope scope, String query) {
    return memory.recall(who, scope, query, 1, MemoryFilter.any(), false).getFirst().id();
  }

  @Test
  void fusionTypeSetOnTheBuilderChangesWhichMemoryLeads() {
    try (var rrf = seeded(Memory.builder().embedder(EMBEDDER).retrieval(plain()).build());
        var additive =
            seeded(
                Memory.builder()
                    .embedder(EMBEDDER)
                    .retrieval(plain().withFusionType(FusionType.ADDITIVE))
                    .build());
        var adaptive =
            seeded(
                Memory.builder()
                    .embedder(EMBEDDER)
                    .retrieval(plain().withFusionType(FusionType.ADAPTIVE))
                    .build())) {
      assertThat(top(rrf, FALCON_READER, FALCONS, FALCON)).isEqualTo("A");
      assertThat(top(additive, FALCON_READER, FALCONS, FALCON)).isEqualTo("B");

      assertThat(top(additive, HERON_READER, HERONS, HERON)).isNotEqualTo("P");
      assertThat(top(adaptive, HERON_READER, HERONS, HERON)).isEqualTo("P");
      // A zero weight down-weights the lexical channel; it does not remove what it found.
      assertThat(
              adaptive.recall(HERON_READER, HERONS, HERON, 3, MemoryFilter.any(), false).stream()
                  .map(MemoryRecord::id)
                  .toList())
          .containsExactlyInAnyOrder("P", "Q", "R");
    }
  }

  /**
   * Adaptive fusion keeps what a zero-weight channel found. Semantic finds the stripes and horse
   * memories (the zebra ones are orthogonal, cosine 0, below the floor); BM25 finds the two zebra
   * memories with tied scores, so adaptive weighs that channel 0. Asked for four, recall returns
   * all four.
   */
  @Test
  void adaptiveFusionReturnsEveryMatchedCandidateUpToK() {
    var zebras = MemoryScope.of("acme", "zebras");
    var reader = Principal.user("zebras", "acme");
    try (var adaptive =
        Memory.builder()
            .embedder(EMBEDDER)
            .retrieval(plain().withFusionType(FusionType.ADAPTIVE))
            .build()) {
      var id = 0;
      for (var text :
          List.of(
              "Notes on stripes and grazing",
              "Horse care for the winter",
              "zebra crossing",
              "zebra herd")) {
        adaptive.remember(
            reader,
            MemoryRecord.create(
                "z" + id++, zebras, "semantic", text, Map.of("authority", "AGENT"), T0));
      }
      assertThat(adaptive.recall(reader, zebras, "zebra", 4, MemoryFilter.any(), false))
          .extracting(MemoryRecord::content)
          .containsExactlyInAnyOrder(
              "Notes on stripes and grazing",
              "Horse care for the winter",
              "zebra crossing",
              "zebra herd");
    }
  }

  /**
   * With agent-private isolation, six planner notes rank above the coder's three. The coder asks
   * for two and gets two of its own, with and without a reranker, and the reranker never sees a
   * planner note: unreadable records are dropped before the cut to k and before rerank.
   */
  @Test
  void anAgentGetsKOfItsOwnMemoriesWhenAnotherAgentsPrivateOnesRankAbove() {
    var team = MemoryScope.of("acme", "team");
    var planner = Principal.agent("planner", "acme", "team");
    var coder = Principal.agent("coder", "acme", "team");
    var drafts =
        List.of(
            "Planner draft one",
            "Planner draft two",
            "Planner draft three",
            "Planner draft four",
            "Planner draft five",
            "Planner draft six");
    var memos = List.of("Coder memo one", "Coder memo two", "Coder memo three");
    var reranker =
        new ReversingReranker() {
          final List<String> seen = new ArrayList<>();

          @Override
          public List<Integer> rerank(String query, List<String> documents) {
            seen.addAll(documents);
            return super.rerank(query, documents);
          }
        };
    try (var plainMemory = Memory.builder().embedder(EMBEDDER).retrieval(plain()).build();
        var reranked =
            Memory.builder().embedder(EMBEDDER).retrieval(plain()).reranker(reranker, 3).build()) {
      for (var memory : List.of(plainMemory, reranked)) {
        memory
            .secured()
            .isolation(
                new com.integrallis.memory.api.security.IsolationPolicy(
                    false, false, true, List.of()));
        var id = 0;
        for (var text : drafts) {
          memory.remember(
              planner,
              MemoryRecord.create(
                  "p" + id++,
                  team.withAgent("planner"),
                  "semantic",
                  text,
                  Map.of("authority", "AGENT"),
                  T0));
        }
        for (var text : memos) {
          memory.remember(
              coder,
              MemoryRecord.create(
                  "c" + id++,
                  team.withAgent("coder"),
                  "semantic",
                  text,
                  Map.of("authority", "AGENT"),
                  T0));
        }
        var served =
            memory.recall(
                coder,
                team.withAgent("coder"),
                "release notes location",
                2,
                MemoryFilter.any(),
                false);
        assertThat(served).extracting(MemoryRecord::content).hasSize(2).allMatch(memos::contains);
      }
      assertThat(reranker.seen).isNotEmpty().noneMatch(drafts::contains);
    }
  }

  @Test
  void difficultyGateSkipsTheRerankerOnlyWhenFirstStageIsConfident() {
    var gated = new ReversingReranker();
    var ungated = new ReversingReranker();
    try (var withGate =
            seeded(
                Memory.builder()
                    .embedder(EMBEDDER)
                    .retrieval(plain().semanticOnly().withDifficultyGateThreshold(0.9f))
                    .reranker(gated, 3)
                    .build());
        var withoutGate =
            seeded(
                Memory.builder()
                    .embedder(EMBEDDER)
                    .retrieval(plain().semanticOnly())
                    .reranker(ungated, 3)
                    .build())) {
      // Confident (top cosine 1.0 >= 0.9): the gate skips the reranker, the fused leader returns.
      assertThat(top(withGate, FALCON_READER, FALCONS, FALCON)).isEqualTo("A");
      assertThat(gated.calls).hasValue(0);
      // Without the gate the same query is reranked (reversed), so the leader changes.
      assertThat(top(withoutGate, FALCON_READER, FALCONS, FALCON)).isNotEqualTo("A");
      assertThat(ungated.calls).hasValue(1);

      // Uncertain (top cosine 0.80 < 0.9): the gate lets the reranker run.
      top(withGate, FALCON_READER, FALCONS, WREN);
      assertThat(gated.calls).hasValue(1);
      assertThat(withGate.engine().rerankSkippedByGate()).isEqualTo(1);
      assertThat(withGate.engine().rerankRuns()).isEqualTo(1);
    }
  }

  @Test
  void intentClassifierOnTheBuilderSkipsTheRerankerForATemporalQuery() {
    var routed = new ReversingReranker();
    var unrouted = new ReversingReranker();
    try (var withIntent =
            seeded(
                Memory.builder()
                    .embedder(EMBEDDER)
                    .retrieval(plain())
                    .reranker(routed, 3)
                    .intentClassifier(new HeuristicIntentClassifier())
                    .build());
        var withoutIntent =
            seeded(
                Memory.builder()
                    .embedder(EMBEDDER)
                    .retrieval(plain())
                    .reranker(unrouted, 3)
                    .build())) {
      assertThat(withIntent.engine().intentClassifier()).isPresent();
      assertThat(withoutIntent.engine().intentClassifier()).isEmpty();

      // TEMPORAL: the heuristic gate skips rerank.
      top(withIntent, FALCON_READER, FALCONS, WHEN_FALCON);
      assertThat(routed.calls).hasValue(0);
      // GENERAL: the same store still reranks.
      top(withIntent, FALCON_READER, FALCONS, FALCON);
      assertThat(routed.calls).hasValue(1);
      // Gate off: the temporal query is reranked like any other.
      top(withoutIntent, FALCON_READER, FALCONS, WHEN_FALCON);
      assertThat(unrouted.calls).hasValue(1);
      assertThat(withIntent.engine().rerankSkippedByIntent()).isEqualTo(1);
      assertThat(withoutIntent.engine().rerankSkippedByIntent()).isZero();
    }
  }
}
