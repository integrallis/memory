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
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.inference.Reranker;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Fusion (#71, #12), the difficulty-gated rerank (#289) and the intent gate (#391) reached through
 * the server's properties: each switch is reported on {@code /api/v1/config} and changes what a
 * search over HTTP returns or whether the reranker runs.
 *
 * <p>The fixture is two corpora under two users. Under "falcons" the semantic and lexical channels
 * disagree: semantic ranks A 1.0, X 0.8, B 0.6, Z 0.1 for "falcon", BM25 ranks B then A. Rank
 * fusion (RRF, k=1) puts A first (1/2 + 1/3 against 1/4 + 1/2); additive normalised fusion puts B
 * first (1 + 0 against 0.56 + 1). "wren" has a best cosine of 0.80, below a 0.9 gate.
 */
class RetrievalKnobsHttpTest {

  static final String A =
      "Notes about the falcon and many other unrelated words written down today";
  static final String X = "Kestrel sighting near the river bank";
  static final String B = "falcon falcon falcon";
  static final String Z = "Owl at midnight";
  static final String FALCON = "falcon";
  static final String WREN = "wren";
  static final String WHEN_WREN = "When did the wren arrive";

  /** Conditional "when": GENERAL, so the intent gate must not skip its rerank. */
  static final String WHEN_CONDITIONAL = "What should I do when the wren is sick?";

  static final String DEPLOY_QUERY = "Where is the deploy key kept?";
  static final String PLANNER_PRIVATE = "The deploy key is kept in the vault.";
  static final String ZEBRA = "zebra";
  static final String NOTES_QUERY = "release notes location";
  static final List<String> PLANNER_DRAFTS =
      List.of(
          "Planner draft one",
          "Planner draft two",
          "Planner draft three",
          "Planner draft four",
          "Planner draft five",
          "Planner draft six");
  static final List<String> CODER_MEMOS =
      List.of("Coder memo one", "Coder memo two", "Coder memo three");

  /** Six planner-private notes rank above the coder's three; the coder asks for two. */
  static String coderSearchOverPrivateNotes(MockMvc mvc, ObjectMapper json) throws Exception {
    for (var text : PLANNER_DRAFTS) {
      remember(mvc, json, Map.of("text", text, "userId", "team", "agentId", "planner"));
    }
    for (var text : CODER_MEMOS) {
      remember(mvc, json, Map.of("text", text, "userId", "team", "agentId", "coder"));
    }
    return mvc.perform(
            post("/api/v1/memories/search")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Map.of(
                            "query",
                            NOTES_QUERY,
                            "userId",
                            "team",
                            "agentId",
                            "coder",
                            "limit",
                            2))))
        .andExpect(status().isOk())
        .andReturn()
        .getResponse()
        .getContentAsString();
  }

  static final Map<String, float[]> VECTORS =
      Map.ofEntries(
          Map.entry(FALCON, new float[] {1, 0, 0, 0}),
          Map.entry(WREN, new float[] {0, 0.6f, 0, 0.8f}),
          Map.entry(WHEN_WREN, new float[] {0, 0.6f, 0, 0.8f}),
          Map.entry(A, new float[] {1, 0, 0, 0}),
          Map.entry(X, new float[] {0.8f, 0.6f, 0, 0}),
          Map.entry(B, new float[] {0.6f, 0, 0.8f, 0}),
          Map.entry(Z, new float[] {0.1f, 0, 0, 0.995f}),
          Map.entry("Who founded Acme?", new float[] {0, 0, 1, 0}),
          Map.entry("Ada founded Acme.", new float[] {0, 0, 1, 0}),
          Map.entry("Acme is based in Leeds.", new float[] {0, 0.6f, 0.8f, 0}),
          Map.entry("Leeds is in Yorkshire.", new float[] {0, 0.8f, 0.6f, 0}),
          Map.entry("Acme employs Bob.", new float[] {0.6f, 0, 0.8f, 0}),
          Map.entry(WHEN_CONDITIONAL, new float[] {0, 0.6f, 0, 0.8f}),
          // The agent-private side channel: the planner's private note matches the query exactly.
          Map.entry(DEPLOY_QUERY, new float[] {0, 0, 0, 1}),
          Map.entry(PLANNER_PRIVATE, new float[] {0, 0, 0, 1}),
          Map.entry("Deploy notes for Friday.", new float[] {0, 0.8f, 0, 0.6f}),
          Map.entry("Keys rotate monthly.", new float[] {0.866f, 0, 0, 0.5f}),
          // Adaptive fusion: semantic finds two, BM25 finds two others with tied scores.
          Map.entry(ZEBRA, new float[] {1, 0, 0, 0}),
          Map.entry("Notes on stripes and grazing", new float[] {0.9f, 0.4359f, 0, 0}),
          Map.entry("Horse care for the winter", new float[] {0.5f, 0.866f, 0, 0}),
          Map.entry("zebra crossing", new float[] {0, 0, 1, 0}),
          Map.entry("zebra herd", new float[] {0, 0, 0, 1}),
          // Many private memories ranked above: six planner notes at cosine 0.75 to the query
          // (mutually at most 0.56, below admission's 0.90 near-duplicate line), three coder notes
          // at 0.6, 0.5 and 0.4.
          Map.entry(NOTES_QUERY, new float[] {0, 0, 0, 1}),
          Map.entry("Planner draft one", new float[] {0.66f, 0, 0, 0.75f}),
          Map.entry("Planner draft two", new float[] {-0.66f, 0, 0, 0.75f}),
          Map.entry("Planner draft three", new float[] {0, 0.66f, 0, 0.75f}),
          Map.entry("Planner draft four", new float[] {0, -0.66f, 0, 0.75f}),
          Map.entry("Planner draft five", new float[] {0, 0, 0.66f, 0.75f}),
          Map.entry("Planner draft six", new float[] {0, 0, -0.66f, 0.75f}),
          Map.entry("Coder memo one", new float[] {0.4619f, 0.4619f, 0.4619f, 0.6f}),
          Map.entry("Coder memo two", new float[] {0.5f, -0.5f, 0.5f, 0.5f}),
          Map.entry("Coder memo three", new float[] {-0.5292f, 0.5292f, 0.5292f, 0.4f}));

  /** A real reranker that reverses what it is given and counts its calls. */
  static final class ReversingReranker implements Reranker {
    final AtomicInteger calls = new AtomicInteger();
    final List<String> seen = new java.util.concurrent.CopyOnWriteArrayList<>();

    @Override
    public List<Integer> rerank(String query, List<String> documents) {
      calls.incrementAndGet();
      seen.addAll(documents);
      var order = new ArrayList<Integer>(documents.size());
      for (var i = documents.size() - 1; i >= 0; i--) {
        order.add(i);
      }
      return order;
    }
  }

  @TestConfiguration
  static class Fixture {
    @Bean
    Embedder embedder() {
      return new Embedder() {
        @Override
        public float[] embed(String text) {
          var known = VECTORS.get(text);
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
    }

    @Bean
    ReversingReranker reranker() {
      return new ReversingReranker();
    }
  }

  static void seed(MockMvc mvc, ObjectMapper json) throws Exception {
    for (var text : List.of(A, X, B, Z)) {
      var body = new LinkedHashMap<String, Object>();
      body.put("text", text);
      body.put("memoryType", "semantic");
      body.put("userId", "falcons");
      mvc.perform(
              post("/api/v1/memories")
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(json.writeValueAsString(Authored.body(body))))
          .andExpect(status().isCreated());
    }
  }

  static String top(MockMvc mvc, ObjectMapper json, String query) throws Exception {
    var response =
        mvc.perform(
                post("/api/v1/memories/search")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(
                        json.writeValueAsString(
                            Map.of("query", query, "userId", "falcons", "limit", 1))))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
    return json.readTree(response).path("data").path(0).path("text").asString();
  }

  static JsonNode config(MockMvc mvc, ObjectMapper json) throws Exception {
    var body = mvc.perform(get("/api/v1/config")).andReturn().getResponse().getContentAsString();
    return json.readTree(body).path("data");
  }

  /**
   * Every knob on: additive fusion, rerank with a 0.9 difficulty gate, the heuristic intent gate.
   */
  @Nested
  @SpringBootTest(
      properties = {
        "memory.server.index=brute",
        "memory.server.retrieval.recency=off",
        "memory.server.retrieval.fusion=additive",
        "memory.server.rerank.enabled=true",
        "memory.server.rerank.difficulty-gate=0.9",
        "memory.server.retrieval.intent-gate=heuristic"
      })
  @AutoConfigureMockMvc
  @ActiveProfiles("test")
  @Import(Fixture.class)
  class KnobsOn {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired ReversingReranker reranker;

    @Test
    void configReportsEachKnob() throws Exception {
      var config = config(mvc, json);
      assertThat(config.path("fusion").asString()).isEqualTo("additive");
      assertThat(config.path("rerankDifficultyGate").asString()).isEqualTo("0.9");
      assertThat(config.path("intentGate").asString()).isEqualTo("heuristic");
      assertThat(config.path("retrieval").asString())
          .contains("fusion=additive")
          .contains("gate=0.9");
    }

    @Test
    void eachKnobChangesWhatASearchDoes() throws Exception {
      seed(mvc, json);
      var before = reranker.calls.get();

      // Confident query (best cosine 1.0 >= 0.9): the gate skips the reranker, so what returns is
      // the additive fusion's leader, B (RRF's leader is A; the reranker would have reversed it).
      assertThat(top(mvc, json, FALCON)).isEqualTo(B);
      assertThat(reranker.calls.get() - before).isZero();

      // Uncertain query (best cosine 0.80 < 0.9): the reranker runs.
      top(mvc, json, WREN);
      assertThat(reranker.calls.get() - before).isEqualTo(1);

      // The same uncertain query asked temporally: the intent gate skips the reranker.
      top(mvc, json, WHEN_WREN);
      assertThat(reranker.calls.get() - before).isEqualTo(1);

      // /config counts what the precision stage did: one rerank, one skip by each gate.
      var counters = config(mvc, json);
      assertThat(counters.path("rerankRuns").asString()).isEqualTo("1");
      assertThat(counters.path("rerankSkippedByGate").asString()).isEqualTo("1");
      assertThat(counters.path("rerankSkippedByIntent").asString()).isEqualTo("1");

      // A conditional "when" is not temporal: the intent gate leaves it to the reranker.
      top(mvc, json, WHEN_CONDITIONAL);
      var after = config(mvc, json);
      assertThat(after.path("rerankRuns").asString()).isEqualTo("2");
      assertThat(after.path("rerankSkippedByIntent").asString()).isEqualTo("1");
    }
  }

  /** No knob set: RRF, no gate, no intent routing, and rerank off. */
  @Nested
  @SpringBootTest(properties = {"memory.server.index=brute", "memory.server.retrieval.recency=off"})
  @AutoConfigureMockMvc
  @ActiveProfiles("test")
  @Import(Fixture.class)
  class Defaults {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;

    @Test
    void configReportsTheDefaultsAndRrfLeadsWithA() throws Exception {
      var config = config(mvc, json);
      assertThat(config.path("fusion").asString()).isEqualTo("rrf");
      assertThat(config.path("rerankDifficultyGate").asString()).isEmpty();
      assertThat(config.path("intentGate").asString()).isEqualTo("off");
      assertThat(config.path("retrieval").asString())
          .doesNotContain("fusion=")
          .doesNotContain("gate=");

      seed(mvc, json);
      assertThat(top(mvc, json, FALCON)).isEqualTo(A);
    }
  }

  /** Rerank on with the gate at 0: every query is reranked, so the gate is what skipped above. */
  @Nested
  @SpringBootTest(
      properties = {
        "memory.server.index=brute",
        "memory.server.retrieval.recency=off",
        "memory.server.retrieval.fusion=additive",
        "memory.server.rerank.enabled=true"
      })
  @AutoConfigureMockMvc
  @ActiveProfiles("test")
  @Import(Fixture.class)
  class RerankWithoutGates {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired ReversingReranker reranker;

    @Test
    void everyQueryIsReranked() throws Exception {
      assertThat(config(mvc, json).path("rerankDifficultyGate").asString()).isEqualTo("0.0");
      assertThat(config(mvc, json).path("intentGate").asString()).isEqualTo("off");
      seed(mvc, json);
      var before = reranker.calls.get();
      assertThat(top(mvc, json, FALCON)).isNotEqualTo(B);
      top(mvc, json, WHEN_WREN);
      assertThat(reranker.calls.get() - before).isEqualTo(2);
      var counters = config(mvc, json);
      assertThat(counters.path("rerankRuns").asString()).isEqualTo("2");
      assertThat(counters.path("rerankSkippedByGate").asString()).isEqualTo("0");
      assertThat(counters.path("rerankSkippedByIntent").asString()).isEqualTo("0");
    }
  }

  /**
   * A chain of three claims: Ada-Acme, Acme-Leeds, Leeds-Yorkshire. "Who founded Acme?" retrieves
   * the Ada claim first (the toy embedder points both the same way); from the seeds Acme and Ada,
   * the Leeds claim is one hop away and the Yorkshire claim two.
   */
  static void seedClaims(MockMvc mvc, ObjectMapper json) throws Exception {
    for (var claim :
        List.of(
            List.of("Ada founded Acme.", "Ada", "founded", "Acme"),
            List.of("Acme is based in Leeds.", "Acme", "based-in", "Leeds"),
            List.of("Leeds is in Yorkshire.", "Leeds", "located-in", "Yorkshire"))) {
      var body = new LinkedHashMap<String, Object>();
      body.put("text", claim.get(0));
      body.put("memoryType", "semantic");
      body.put("userId", "claims");
      body.put("subject", claim.get(1));
      body.put("predicate", claim.get(2));
      body.put("object", claim.get(3));
      mvc.perform(
              post("/api/v1/memories")
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(json.writeValueAsString(Authored.body(body))))
          .andExpect(status().isCreated());
    }
  }

  /**
   * How many walk narrations a search over the claims serves. Expansion renders what a claim walk
   * crossed as one synthetic record whose id starts {@code walk:}, kept within the page.
   */
  static int walks(MockMvc mvc, ObjectMapper json, String query) throws Exception {
    var walks = 0;
    for (var row : json.readTree(searchClaims(mvc, json, query)).path("data")) {
      if (row.path("id").asString().startsWith("walk:")) {
        walks++;
      }
    }
    return walks;
  }

  /** The raw body of a one-result search over the claims. */
  static String searchClaims(MockMvc mvc, ObjectMapper json, String query) throws Exception {
    return mvc.perform(
            post("/api/v1/memories/search")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Map.of("query", query, "userId", "claims", "limit", 1))))
        .andExpect(status().isOk())
        .andReturn()
        .getResponse()
        .getContentAsString();
  }

  static final String ENTITY_QUERY = "Who founded Acme?";

  /**
   * The intent gate on with graph-hops=0: an ENTITY query must not walk claim edges. A setting
   * means the same thing on every path, so the gate may skip rerank but never raises the depth an
   * operator set.
   */
  @Nested
  @SpringBootTest(
      properties = {
        "memory.server.index=brute",
        "memory.server.retrieval.intent-gate=heuristic",
        "memory.server.rerank.enabled=true",
        "memory.server.retrieval.graph-hops=0"
      })
  @AutoConfigureMockMvc
  @ActiveProfiles("test")
  @Import(Fixture.class)
  class IntentGateKeepsGraphHopsZero {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;

    @Test
    void anEntityQueryIsNotExpanded() throws Exception {
      assertThat(config(mvc, json).path("graphHops").asString()).isEqualTo("0");
      assertThat(config(mvc, json).path("intentGate").asString()).isEqualTo("heuristic");
      seedClaims(mvc, json);
      assertThat(walks(mvc, json, ENTITY_QUERY)).isZero();
    }
  }

  /**
   * The control: the same claims and query with expansion allowed do walk, so zero above is real.
   */
  @Nested
  @SpringBootTest(
      properties = {"memory.server.index=brute", "memory.server.retrieval.graph-hops=1"})
  @AutoConfigureMockMvc
  @ActiveProfiles("test")
  @Import(Fixture.class)
  class GraphHopsOneExpands {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;

    @Test
    void theSameEntityQueryIsExpanded() throws Exception {
      seedClaims(mvc, json);
      assertThat(walks(mvc, json, ENTITY_QUERY)).isEqualTo(1);
      // graph-hops=1 walks exactly one hop: the Leeds claim is in, the Yorkshire claim two hops
      // out is not.
      assertThat(searchClaims(mvc, json, ENTITY_QUERY))
          .contains("Leeds")
          .doesNotContain("Yorkshire");
    }
  }

  static void remember(MockMvc mvc, ObjectMapper json, Map<String, Object> fields)
      throws Exception {
    var body = new LinkedHashMap<String, Object>(fields);
    body.put("memoryType", "semantic");
    mvc.perform(
            post("/api/v1/memories")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Authored.body(body))))
        .andExpect(status().isCreated());
  }

  /**
   * The difficulty gate reads only what the caller is served. With agent-private isolation, the
   * planner's private note matches the coder's query exactly; the coder never sees it, so it must
   * not decide whether the coder's recall is reranked (otherwise reranked-or-not would reveal that
   * another agent holds a near-verbatim memory).
   */
  @Nested
  @SpringBootTest(
      properties = {
        "memory.server.index=brute",
        "memory.server.retrieval.recency=off",
        "memory.server.isolation.agent-private=true",
        "memory.server.rerank.enabled=true",
        "memory.server.rerank.difficulty-gate=0.9"
      })
  @AutoConfigureMockMvc
  @ActiveProfiles("test")
  @Import(Fixture.class)
  class GateIgnoresAnotherAgentsPrivateMemory {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;

    @Test
    void theCodersRecallIsRerankedAndThePlannersNoteIsNotServed() throws Exception {
      remember(mvc, json, Map.of("text", PLANNER_PRIVATE, "userId", "ops", "agentId", "planner"));
      remember(
          mvc,
          json,
          Map.of("text", "Deploy notes for Friday.", "userId", "ops", "agentId", "coder"));
      remember(
          mvc, json, Map.of("text", "Keys rotate monthly.", "userId", "ops", "agentId", "coder"));
      var body =
          mvc.perform(
                  post("/api/v1/memories/search")
                      .contentType(MediaType.APPLICATION_JSON)
                      .content(
                          json.writeValueAsString(
                              Map.of(
                                  "query",
                                  DEPLOY_QUERY,
                                  "userId",
                                  "ops",
                                  "agentId",
                                  "coder",
                                  "limit",
                                  2))))
              .andExpect(status().isOk())
              .andReturn()
              .getResponse()
              .getContentAsString();
      assertThat(body).doesNotContain(PLANNER_PRIVATE);
      var counters = config(mvc, json);
      // Best served cosine is 0.6, below 0.9: the reranker runs.
      assertThat(counters.path("rerankSkippedByGate").asString()).isEqualTo("0");
      assertThat(counters.path("rerankRuns").asString()).isEqualTo("1");
    }
  }

  /**
   * Adaptive fusion over HTTP keeps candidates only a zero-weight channel found: BM25 finds the two
   * "zebra" memories with tied scores (weight 0), semantic finds two others. Asked for four, recall
   * returns four.
   */
  @Nested
  @SpringBootTest(
      properties = {
        "memory.server.index=brute",
        "memory.server.retrieval.recency=off",
        "memory.server.retrieval.fusion=adaptive"
      })
  @AutoConfigureMockMvc
  @ActiveProfiles("test")
  @Import(Fixture.class)
  class AdaptiveKeepsEveryCandidate {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;

    @Test
    void recallReturnsEveryMatchedCandidateUpToK() throws Exception {
      for (var text :
          List.of(
              "Notes on stripes and grazing",
              "Horse care for the winter",
              "zebra crossing",
              "zebra herd")) {
        remember(mvc, json, Map.of("text", text, "userId", "zebras"));
      }
      var body =
          mvc.perform(
                  post("/api/v1/memories/search")
                      .contentType(MediaType.APPLICATION_JSON)
                      .content(
                          json.writeValueAsString(
                              Map.of("query", ZEBRA, "userId", "zebras", "limit", 4))))
              .andExpect(status().isOk())
              .andReturn()
              .getResponse()
              .getContentAsString();
      assertThat(json.readTree(body).path("data").size()).isEqualTo(4);
      assertThat(body).contains("zebra crossing").contains("zebra herd");

      // #12: /config counts the gate. BM25's two hits tie, so the lexical channel's separation is
      // 0 and it was weighted 0: one fusion, one zeroed channel. Nothing of the recall itself is
      // reported (review of #600): /config is store-global, and a recall's scores, candidate count
      // and weights belong to the principal who recalled.
      var config =
          json.readTree(
                  mvc.perform(get("/api/v1/config"))
                      .andExpect(status().isOk())
                      .andReturn()
                      .getResponse()
                      .getContentAsString())
              .path("data");
      assertThat(config.path("retrieval").asString()).contains("fusion=adaptive gate=separation");
      var gate = new java.util.TreeMap<String, String>();
      config
          .propertyNames()
          .forEach(
              name -> {
                if (name.startsWith("fusion.gate")) {
                  gate.put(name, config.path(name).asString());
                }
              });
      assertThat(gate)
          .containsExactlyEntriesOf(
              new java.util.TreeMap<>(
                  Map.of(
                      "fusion.gate", "separation (top-second)/(top-min) per channel",
                      "fusion.gate.fusions", "1",
                      "fusion.gate.channelZeroed", "1",
                      "fusion.gate.allFlat", "0")));
    }
  }

  /**
   * The caller gets min(k, readable matches) even when another agent's private memories rank above
   * every one of its own: unreadable records are dropped before the result is cut to k, not after.
   * Without rerank, recall used to cut the fused list to k (all planner notes) and security then
   * dropped them all.
   */
  @Nested
  @SpringBootTest(
      properties = {
        "memory.server.index=brute",
        "memory.server.retrieval.recency=off",
        "memory.server.isolation.agent-private=true"
      })
  @AutoConfigureMockMvc
  @ActiveProfiles("test")
  @Import(Fixture.class)
  class PrivateMemoriesRankedAboveWithoutRerank {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;

    @Test
    void theCoderGetsTwoOfItsOwnMemories() throws Exception {
      var body = coderSearchOverPrivateNotes(mvc, json);
      var texts = new ArrayList<String>();
      json.readTree(body).path("data").forEach(row -> texts.add(row.path("text").asString()));
      assertThat(texts).hasSize(2).allMatch(CODER_MEMOS::contains);
    }
  }

  /**
   * The same with rerank on: the reranker sees only what the caller will be served, so no planner
   * note reaches it, and the caller still gets two of its own.
   */
  @Nested
  @SpringBootTest(
      properties = {
        "memory.server.index=brute",
        "memory.server.retrieval.recency=off",
        "memory.server.isolation.agent-private=true",
        "memory.server.rerank.enabled=true"
      })
  @AutoConfigureMockMvc
  @ActiveProfiles("test")
  @Import(Fixture.class)
  class PrivateMemoriesRankedAboveWithRerank {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired ReversingReranker reranker;

    @Test
    void theRerankerNeverSeesAPlannerNoteAndTheCoderGetsTwo() throws Exception {
      var body = coderSearchOverPrivateNotes(mvc, json);
      var texts = new ArrayList<String>();
      json.readTree(body).path("data").forEach(row -> texts.add(row.path("text").asString()));
      assertThat(texts).hasSize(2).allMatch(CODER_MEMOS::contains);
      assertThat(reranker.seen).isNotEmpty().noneMatch(PLANNER_DRAFTS::contains);
    }
  }

  /**
   * A claim walk counts claims read through a grant against the grant's cap, together with the
   * records served. With coder>planner:1, the coder asks for the planner's Leeds claim verbatim: it
   * is served and spends the cap, so the walk from Acme may not narrate the planner's other claim
   * (Bob) one hop away.
   */
  @Nested
  @SpringBootTest(
      properties = {
        "memory.server.index=brute",
        "memory.server.retrieval.recency=off",
        "memory.server.isolation.agent-private=true",
        "memory.server.isolation.grants=coder>planner:1",
        "memory.server.retrieval.graph-hops=1"
      })
  @AutoConfigureMockMvc
  @ActiveProfiles("test")
  @Import(Fixture.class)
  class ClaimWalkRespectsAGrantsCap {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;

    @Test
    void theWalkDoesNotNarrateAPlannerClaimOnceTheCapIsSpent() throws Exception {
      remember(
          mvc,
          json,
          Map.of(
              "text",
              "Ada founded Acme.",
              "userId",
              "crew",
              "agentId",
              "coder",
              "subject",
              "Ada",
              "predicate",
              "founded",
              "object",
              "Acme"));
      remember(
          mvc,
          json,
          Map.of(
              "text",
              "Acme is based in Leeds.",
              "userId",
              "crew",
              "agentId",
              "planner",
              "subject",
              "Acme",
              "predicate",
              "based-in",
              "object",
              "Leeds"));
      remember(
          mvc,
          json,
          Map.of(
              "text",
              "Acme employs Bob.",
              "userId",
              "crew",
              "agentId",
              "planner",
              "subject",
              "Acme",
              "predicate",
              "employs",
              "object",
              "Bob"));
      var body =
          mvc.perform(
                  post("/api/v1/memories/search")
                      .contentType(MediaType.APPLICATION_JSON)
                      .content(
                          json.writeValueAsString(
                              Map.of(
                                  "query",
                                  "Acme is based in Leeds.",
                                  "userId",
                                  "crew",
                                  "agentId",
                                  "coder",
                                  "limit",
                                  2))))
              .andExpect(status().isOk())
              .andReturn()
              .getResponse()
              .getContentAsString();
      assertThat(body).contains("Acme is based in Leeds.").doesNotContain("Bob");
    }
  }

  /**
   * The REST claim walk reads only what its caller may read (PR #451 final check): the same
   * predicate as recall, the evaluator's clearance check included, not agent ownership alone. A
   * CONFIDENTIAL claim is above an agent's default clearance, so it is no edge in the agent's walk;
   * the user it is about may read it, so it is in theirs.
   */
  @Nested
  @SpringBootTest(properties = {"memory.server.index=brute"})
  @AutoConfigureMockMvc
  @ActiveProfiles("test")
  @Import(Fixture.class)
  class WalkRespectsClearance {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired com.integrallis.memory.facade.Memory memory;

    private String walk(String agentId) throws Exception {
      var body = new LinkedHashMap<String, Object>();
      body.put("userId", "vault");
      body.put("query", "Who founded Acme?");
      body.put("maxHops", 2);
      if (agentId != null) {
        body.put("agentId", agentId);
      }
      return mvc.perform(
              post("/api/v1/memories/walk")
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(json.writeValueAsString(body)))
          .andExpect(status().isOk())
          .andReturn()
          .getResponse()
          .getContentAsString();
    }

    @Test
    void aConfidentialClaimIsNoEdgeInAnUnclearedAgentsWalk() throws Exception {
      var scope = com.integrallis.memory.api.model.MemoryScope.of("default", "vault");
      var t0 = java.time.Instant.parse("2026-03-01T00:00:00Z");
      memory
          .engine()
          .remember(
              com.integrallis.memory.api.model.MemoryRecord.create(
                  "open",
                  scope,
                  "semantic",
                  "Ada founded Acme.",
                  Map.of(
                      "authority",
                      "AGENT",
                      "subject",
                      "ada",
                      "predicate",
                      "founded",
                      "object",
                      "Acme"),
                  t0),
              new float[] {0, 0, 1, 0});
      memory
          .engine()
          .remember(
              com.integrallis.memory.api.model.MemoryRecord.create(
                      "secret",
                      scope,
                      "semantic",
                      "Acme is negotiating to acquire Globex.",
                      Map.of(
                          "authority",
                          "AGENT",
                          "subject",
                          "acme",
                          "predicate",
                          "acquiring",
                          "object",
                          "Globex"),
                      t0)
                  .withAccess(
                      com.integrallis.memory.api.security.AccessPolicy.defaults()
                          .withSensitivity(
                              com.integrallis.memory.api.security.Sensitivity.CONFIDENTIAL)),
              new float[] {0, 1, 0, 0});

      assertThat(walk("coder")).contains("Ada founded Acme.").doesNotContain("Globex");
      assertThat(walk(null)).contains("Globex");
    }
  }

  private static void refusesToStart(String expected, String... properties) {
    var args = new ArrayList<>(List.of("--server.port=0", "--server.address=127.0.0.1"));
    args.add("--memory.server.index=brute");
    args.addAll(List.of(properties));
    assertThatThrownBy(
            () ->
                new SpringApplicationBuilder(MemoryServerApplication.class, Fixture.class)
                    .profiles("test")
                    .run(args.toArray(String[]::new))
                    .close())
        .hasRootCauseInstanceOf(IllegalArgumentException.class)
        .rootCause()
        .hasMessageContaining(expected);
  }

  @Test
  void aDifficultyGateWithoutTheRerankerStopsTheServer() {
    refusesToStart(
        "needs memory.server.rerank.enabled=true", "--memory.server.rerank.difficulty-gate=0.9");
  }

  @Test
  void aDifficultyGateOverLexicalOnlyRetrievalStopsTheServer() {
    refusesToStart(
        "has none",
        "--memory.server.rerank.enabled=true",
        "--memory.server.rerank.difficulty-gate=0.9",
        "--memory.server.retrieval.mode=lexical");
  }

  @Test
  void theModelIntentGateIsRefusedBecauseNoModelClassifierExists() {
    refusesToStart(
        "no model-backed intent classifier", "--memory.server.retrieval.intent-gate=model");
  }

  @Test
  void anUnknownFusionStopsTheServer() {
    refusesToStart("expected rrf, additive or adaptive", "--memory.server.retrieval.fusion=borda");
  }
}
