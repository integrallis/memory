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
package com.integrallis.memory.bench;

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.BlendNormalisation;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.bench.dataset.DatasetSource;
import com.integrallis.memory.bench.dataset.EvalSet;
import com.integrallis.memory.bench.dataset.LongMemEvalEvalSet;
import com.integrallis.memory.bench.dataset.MusiqueEvalSet;
import com.integrallis.memory.bench.dataset.SupportingFactsEvalSet;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.inference.LocalReranker;
import com.integrallis.memory.inference.ModelRef;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Runs the retrieval ablations against a published dataset, so the numbers say something about the
 * system rather than about whoever wrote the questions.
 *
 * <p>Run with {@code ./gradlew :memory-bench:runDataset}, optionally naming ablation groups: {@code
 * --args="retrievers floor"}. Configuration:
 *
 * <ul>
 *   <li>{@code -Dmemory.bench.dataset=musique} — which dataset
 *   <li>{@code -Dmemory.bench.limit=200} — how many questions; embedding the full set is slow
 *   <li>{@code -Dmemory.bench.k=5} — results returned per query
 *   <li>{@code -Dmemory.bench.rerank=mxbai-rerank-xsmall} — a reranking stage after hybrid fusion:
 *       a short name, a modeljars coordinate, {@code identity} (a control that keeps retrieval
 *       order), or {@code off}, the default
 *   <li>{@code -Dmemory.bench.rerankOverFetch=3} — candidates per result handed to the reranker
 *   <li>{@code -Dmemory.bench.rerankPairs=pairs.jsonl} — also record every pair the reranking stage
 *       is handed, for {@link RerankWindowProbe}
 *   <li>{@code -Dmemory.bench.prefixes=embeddinggemma2-retrieval} — a named set of query and
 *       document prefixes the embedder is given; {@code none}, the default, embeds the raw text
 *   <li>{@code -Dmemory.bench.perQuery=out.tsv} — also write every query's outcome per
 *       configuration, so shards merge exactly rather than from rounded means
 *   <li>{@code -Dmemory.bench.blendNormalisation=raw|max|rank} — how every configuration scales
 *       relevance before the recency and importance blends (#226); unset, the settings' default
 *       ({@code max}). A value off the default appears as {@code blend=} in each settings line
 *   <li>{@code -Dmemory.bench.semanticScores=scores.tsv} — also write each query's two highest raw
 *       cosine similarities over its own documents, from the same exact index the sweep uses and
 *       before any floor, recency or fusion, for first-stage uncertainty signals (#289)
 * </ul>
 *
 * <p>Each query is scored against its own candidate documents in its own store. That is the form
 * the multi-hop sets take, and it also keeps one query's access writes from moving the ranking the
 * next query sees.
 */
public final class DatasetSweep {

  /**
   * Short names for the embedders under comparison, so a run names its model the way results tables
   * do. A full modeljars coordinate is also accepted, and {@code openai:<model>} routes to the API
   * adapter.
   */
  private static final Map<String, String> MODELS =
      Map.of(
          "minilm-l6",
              "org.modeljars.huggingface:second-state.all-minilm-l6-v2-embedding-gguf.q4_k_m:2.0.0-q4_k_m.2",
          "granite-107m",
              "org.modeljars.huggingface:bartowski.granite-embedding-107m-multilingual-gguf.q4_k_m:1.0.0-q4_k_m.2",
          "gemma-300m",
              "org.modeljars.huggingface:ggml-org.embeddinggemma-300m-gguf.q8_0:3.0.0-q8_0.1",
          "qwen3-0.6b",
              "org.modeljars.huggingface:qwen.qwen3-embedding-0.6b-gguf.q8_0:3.0.0-q8_0.2",
          // #184 candidates: the qualified fast-path quantizations of the catalog entries.
          "granite-107m-q8",
              "org.modeljars.huggingface:bartowski.granite-embedding-107m-multilingual-gguf.q8_0:1.0.0-q8_0.2",
          "minilm-l6-q5",
              "org.modeljars.huggingface:second-state.all-minilm-l6-v2-embedding-gguf.q5_0:2.0.0-q5_0.2",
          "embeddinggemma2",
              "org.modeljars.huggingface:ggml-org.embeddinggemma-2-gguf.q8_0:2.0.0-q8_0.1");

  /**
   * Text prepended to the embedder's input only, never to what the store or the lexical channel
   * sees, by name. Each set is copied from the model's own {@code
   * config_sentence_transformers.json} "prompts" (#184): EmbeddingGemma 2's {@code query} and
   * {@code document}, and Qwen3-Embedding's {@code query} (its {@code document} prompt is empty).
   */
  private static final Map<String, EmbeddingPrefixes> PREFIXES =
      Map.of(
          "none", new EmbeddingPrefixes("none", "", ""),
          "embeddinggemma2-retrieval",
              new EmbeddingPrefixes(
                  "embeddinggemma2-retrieval",
                  "task: search result | query: ",
                  "title: none | text: "),
          "qwen3-web-search",
              new EmbeddingPrefixes(
                  "qwen3-web-search",
                  "Instruct: Given a web search query, retrieve relevant passages that answer the"
                      + " query\nQuery:",
                  ""));

  /**
   * The catalog's qualified local rerankers (ModelJars {@code reranking-qualifications.json}), by
   * short name. Each marker is a declared runtime dependency of this module.
   */
  private static final Map<String, String> RERANKERS =
      Map.of(
          "minilm-l6-rerank",
              "org.modeljars.huggingface:cstr.ms-marco-minilm-l-6-v2-gguf.q4_k_imatrix_g7c_f7:2.0.0-q4_k_imatrix_g7c_f7.2",
          "mxbai-rerank-xsmall",
              "org.modeljars.huggingface:mixedbread-ai.mxbai-rerank-xsmall-v1.f16:1.0.0-f16.1");

  private static final String DEFAULT_MODEL = "minilm-l6";
  private static final MemoryScope SCOPE = MemoryScope.of("bench", "eval");

  private DatasetSweep() {}

  /** The embedders' short names, shared by the sweeps that name models the way results do. */
  static Map<String, String> shortNames() {
    return MODELS;
  }

  /**
   * The embedder {@code memory.bench.model} names (#255): a short name, a coordinate, or {@code
   * openai:<model>} for the API adapter; unset, the local {@code minilm-l6}.
   *
   * @param configured the property's value, or {@code null} when unset
   */
  static ModelRef model(String configured) {
    return BenchModels.resolve("memory.bench.model", configured, DEFAULT_MODEL, MODELS);
  }

  public static void main(String[] args) {
    var datasetKey = System.getProperty("memory.bench.dataset", "musique");
    var modelKey = System.getProperty("memory.bench.model", DEFAULT_MODEL);
    var model = model(System.getProperty("memory.bench.model"));
    var modelCoordinate = BenchModels.key(model);
    var limit = Integer.getInteger("memory.bench.limit", 200);
    var k = Integer.getInteger("memory.bench.k", 5);
    var prefixesKey = System.getProperty("memory.bench.prefixes", "none");
    var prefixes = PREFIXES.get(prefixesKey);
    if (prefixes == null) {
      System.out.println(
          "Unknown memory.bench.prefixes '" + prefixesKey + "'; known: " + PREFIXES.keySet());
      return;
    }

    Map<String, List<Ablations.Case>> groups;
    EvalSet evalSet;
    try {
      groups =
          withBlendNormalisation(
              Ablations.select(args), System.getProperty("memory.bench.blendNormalisation"));
      evalSet = load(datasetKey, DatasetSource.named(datasetKey).resolve(), limit);
    } catch (IllegalArgumentException | IllegalStateException e) {
      System.out.println(e.getMessage());
      System.out.println(
          "Datasets available without the network: "
              + String.join(", ", DatasetSource.availableOffline()));
      return;
    }

    // One model instance leaves most of a many-core machine idle, and a benchmark host is chosen
    // for its cores. Default to roughly a third of them, since the model already parallelises
    // internally to about three.
    var workers =
        Integer.getInteger(
            "memory.bench.embedWorkers",
            Math.max(1, Runtime.getRuntime().availableProcessors() / 3));
    CloseableEmbedder embedder;
    try {
      embedder =
          model.hosted()
              ? OpenAiEmbedder.open(model.id())
              : ParallelEmbedder.open(model.id(), workers);
    } catch (RuntimeException e) {
      System.out.println("Embedding model unavailable, nothing to measure: " + e.getMessage());
      return;
    }

    try (embedder) {
      var queries = evalSet.queries();
      var candidates = queries.stream().mapToInt(query -> query.documents().size()).sum();
      System.out.printf(
          "%s — %d queries, %d candidate documents, k=%d, model %d-d%n",
          evalSet.name(), queries.size(), candidates, k, embedder.dimension());
      System.out.printf("Source: %s%n", evalSet.provenance());
      // Whether a recency ablation on this data would mean anything at all.
      var timed = queries.stream().filter(EvalSet.Query::isTimed).count();
      System.out.printf(
          "%d of %d queries carry timestamps%s%n",
          timed,
          queries.size(),
          timed == 0 ? " — recency and decay cannot be measured on this dataset" : "");
      System.out.printf(
          "Embedder: %s (%s), %d-d%n", modelKey, modelCoordinate, embedder.dimension());
      // Stated with the result, escaped, so an arm's prefixes are read from its log rather than
      // inferred from its command line.
      System.out.println("Embedding prefixes: " + prefixes.describe());

      // Embedding dominates the run and does not depend on any setting, so it happens once and is
      // reused across every configuration. Re-encoding identical text per configuration would turn
      // a comparison that takes seconds into one that takes hours.
      var started = Instant.now();
      // One batched call rather than one per text: the model's fixed cost is paid once, which is
      // the difference between a sweep that finishes and one that does not.
      var keys = new ArrayList<String>();
      var texts = embeddingInputs(queries, prefixes, keys);
      var cache = EmbeddingCache.open(modelCoordinate, embedder.dimension());
      // Hits and misses are reported before any work, so a run meant to be all cache hits shows
      // at once whether it is about to spend hours embedding instead.
      var distinct = new java.util.HashSet<>(texts).size();
      var held = cache.cachedCount(texts);
      System.out.printf(
          "Embedding cache %s: %d of %d distinct texts cached, %d to embed%n",
          cache.file(), held, distinct, distinct - held);
      var vectors = cache.embedAll(texts, embedder);
      var documentEmbeddings = new HashMap<String, float[]>();
      var queryEmbeddings = new HashMap<String, float[]>();
      for (var i = 0; i < keys.size(); i++) {
        var key = keys.get(i);
        (key.indexOf('/') < 0 ? queryEmbeddings : documentEmbeddings).put(key, vectors.get(i));
      }
      System.out.printf(
          "Embedded %d texts in %ds (%d reused from cache)%n",
          documentEmbeddings.size() + queryEmbeddings.size(),
          Duration.between(started, Instant.now()).toSeconds(),
          cache.loadedCount());
      if (embedder instanceof ParallelEmbedder parallel && parallel.truncatedCount() > 0) {
        // Stated with the results: a passage cut short may have lost the sentence that answered
        // the query, which caps recall for reasons unrelated to retrieval quality.
        System.out.printf(
            "%d texts exceeded the model's context window and were shortened to fit%n",
            ((ParallelEmbedder) embedder).truncatedCount());
      }
      System.out.println();

      writeSemanticScores(embedder.dimension(), queries, documentEmbeddings, queryEmbeddings);

      var rerankOverFetch = Integer.getInteger("memory.bench.rerankOverFetch", 3);
      try (var stage = RerankStage.open(System.getProperty("memory.bench.rerank", "off"))) {
        var reranker = stage.reranker();
        var pairsFile = System.getProperty("memory.bench.rerankPairs");
        if (reranker != null && pairsFile != null && !pairsFile.isBlank()) {
          reranker.recordPairs(Path.of(pairsFile));
          System.out.println(
              "Recording rerank pairs to " + DisplayPaths.of(Path.of(pairsFile).toAbsolutePath()));
        }
        System.out.println(
            reranker == null
                ? "Reranker: off"
                : "Reranker: " + reranker.id() + " overFetch=" + rerankOverFetch);
        var perQuery = new ArrayList<String>();
        perQuery.add(PER_QUERY_HEADER);
        groups.forEach(
            (name, cases) -> {
              System.out.println(name);
              System.out.println("  configuration          recall@k      MRR   settings");
              for (var ablation : cases) {
                if (reranker != null) {
                  reranker.label(ablation.name());
                }
                var result =
                    evaluate(
                        embedder.dimension(),
                        queries,
                        documentEmbeddings,
                        queryEmbeddings,
                        ablation.settings(),
                        k,
                        reranker,
                        rerankOverFetch);
                System.out.printf(
                    "  %-20s     %6.3f   %6.3f   %s%n",
                    ablation.name(), result.recall(), result.mrr(), ablation.settings().describe());
                if (reranker != null) {
                  System.out.printf(
                      "    rerank %s overFetch=%d: %d calls over %d queries%n",
                      reranker.id(), rerankOverFetch, result.rerankCalls(), queries.size());
                }
                requireRerankCalls(ablation.name(), reranker, result.rerankCalls());
                for (var outcome : result.perQuery()) {
                  perQuery.add(outcome.row(name, ablation.name()));
                }
              }
              System.out.println();
            });
        if (reranker != null) {
          // Laptop wall time inside the model, for planning the next run; not a benchmark.
          System.out.printf(
              "Reranker totals: %d calls, %d candidates scored, %ds inside the reranker%n",
              reranker.calls(), reranker.documents(), reranker.time().toSeconds());
        }
        writePerQuery(perQuery);
      }
    }
  }

  /**
   * Every case with its relevance scaled the way {@code memory.bench.blendNormalisation} names
   * (#226), or the cases unchanged when it is unset. An unknown value fails, so a typo cannot run
   * the default under another arm's name.
   */
  static Map<String, List<Ablations.Case>> withBlendNormalisation(
      Map<String, List<Ablations.Case>> groups, String configured) {
    if (configured == null || configured.isBlank()) {
      return groups;
    }
    BlendNormalisation normalisation;
    try {
      normalisation =
          BlendNormalisation.valueOf(configured.strip().toUpperCase(java.util.Locale.ROOT));
    } catch (IllegalArgumentException e) {
      throw new IllegalArgumentException(
          "unknown memory.bench.blendNormalisation '"
              + configured
              + "'; expected raw, max or rank");
    }
    var out = new java.util.LinkedHashMap<String, List<Ablations.Case>>();
    groups.forEach(
        (name, cases) ->
            out.put(
                name,
                cases.stream()
                    .map(
                        c ->
                            new Ablations.Case(
                                c.name(), c.settings().withBlendNormalisation(normalisation)))
                    .toList()));
    return java.util.Collections.unmodifiableMap(out);
  }

  private static final String PER_QUERY_HEADER =
      "group\tconfiguration\tquery\trelevant\tfound\trecall\treciprocalRank\trerankCalls\treturned";

  /**
   * Writes each query's top two raw cosine similarities over its own documents when {@code
   * memory.bench.semanticScores} is set (#289). The index is the sweep's own exact index, searched
   * without a filter, so the scores are the semantic retriever's before its similarity floor, the
   * recency adjustment and fusion. A query with one document writes an empty second column.
   */
  static void writeSemanticScores(
      int dimension,
      List<EvalSet.Query> queries,
      Map<String, float[]> documentEmbeddings,
      Map<String, float[]> queryEmbeddings) {
    var target = System.getProperty("memory.bench.semanticScores");
    if (target == null || target.isBlank()) {
      return;
    }
    var rows = new ArrayList<String>(queries.size() + 1);
    rows.add("query	top1	top1Score	top2	top2Score");
    for (var query : queries) {
      var index = new BruteForceVectorIndex(dimension);
      query
          .documents()
          .forEach(
              (id, text) ->
                  index.upsert(
                      MemoryRecord.create(
                          id, SCOPE, MemoryType.SEMANTIC, text, Map.of(), query.timeOf(id)),
                      documentEmbeddings.get(keyOf(query, id))));
      var hits = index.search(queryEmbeddings.get(query.id()), 2, MemoryFilter.any());
      var row = new ArrayList<String>(5);
      row.add(query.id());
      for (var i = 0; i < 2; i++) {
        row.add(i < hits.size() ? hits.get(i).id() : "");
        row.add(i < hits.size() ? Float.toString(hits.get(i).score()) : "");
      }
      rows.add(String.join("\t", row));
    }
    try {
      var path = Path.of(target).toAbsolutePath();
      java.nio.file.Files.createDirectories(path.getParent());
      java.nio.file.Files.write(path, rows);
      System.out.println(
          "Semantic scores: " + DisplayPaths.of(path) + " (" + (rows.size() - 1) + " rows)");
    } catch (java.io.IOException e) {
      throw new java.io.UncheckedIOException("cannot write semantic scores to " + target, e);
    }
  }

  private static void writePerQuery(List<String> rows) {
    var target = System.getProperty("memory.bench.perQuery");
    if (target == null || target.isBlank()) {
      return;
    }
    try {
      var path = Path.of(target).toAbsolutePath();
      java.nio.file.Files.createDirectories(path.getParent());
      java.nio.file.Files.write(path, rows);
      System.out.println(
          "Per-query outcomes: " + DisplayPaths.of(path) + " (" + (rows.size() - 1) + " rows)");
    } catch (java.io.IOException e) {
      throw new java.io.UncheckedIOException("cannot write per-query outcomes to " + target, e);
    }
  }

  /**
   * Fails a rerank arm whose stage never ran. A configured reranker that answered no calls means
   * the arm measured the plain pipeline under the rerank arm's name — the exact failure the working
   * agreement records — so it must stop the run rather than print a number.
   */
  static void requireRerankCalls(String configuration, CountingReranker reranker, long calls) {
    if (reranker != null && calls == 0) {
      throw new IllegalStateException(
          "rerank arm "
              + reranker.id()
              + " made zero rerank calls on "
              + configuration
              + "; the stage did not run and this is not a rerank result");
    }
  }

  /** The configured reranking stage, owning whatever model it opened. */
  private record RerankStage(CountingReranker reranker, AutoCloseable owned)
      implements AutoCloseable {

    static RerankStage open(String configured) {
      if (configured.isBlank() || "off".equals(configured)) {
        return new RerankStage(null, null);
      }
      if ("identity".equals(configured)) {
        // The control: the widened pool, handed back in retrieval order. It separates what the
        // over-fetch itself does from what the model's ordering does.
        return new RerankStage(
            new CountingReranker(
                "identity",
                (query, documents) ->
                    java.util.stream.IntStream.range(0, documents.size()).boxed().toList()),
            null);
      }
      var local = LocalReranker.open(RERANKERS.getOrDefault(configured, configured));
      return new RerankStage(new CountingReranker(local.id(), local), local);
    }

    @Override
    public void close() {
      if (reranker != null) {
        reranker.closePairs();
      }
      if (owned != null) {
        try {
          owned.close();
        } catch (Exception e) {
          throw new IllegalStateException("closing the reranker failed", e);
        }
      }
    }
  }

  static EvalSet load(String key, Path file, int limit) {
    return switch (key) {
      case "musique" -> MusiqueEvalSet.load(file, limit);
      case "longmemeval-s" ->
          LongMemEvalEvalSet.load(
              file,
              Integer.getInteger("memory.bench.offset", 0),
              limit,
              System.getProperty("memory.bench.questionType"));
      case "hotpotqa" ->
          SupportingFactsEvalSet.load(
              key,
              "HotpotQA (CC BY-SA 4.0, Yang et al. EMNLP 2018), as distributed with HippoRAG (MIT)",
              file,
              limit);
      case "2wikimultihop" ->
          SupportingFactsEvalSet.load(
              key,
              "2WikiMultihopQA (Apache-2.0, Ho et al. COLING 2020), as distributed with HippoRAG (MIT)",
              file,
              limit);
      default -> throw new IllegalArgumentException("no loader for dataset '" + key + "' yet");
    };
  }

  /**
   * Text prepended to a model's input for queries and for documents. Applied to what is embedded
   * only: the store and the lexical channel keep the raw text, so the lexical line cannot move with
   * a prefix set and stays a gate.
   *
   * @param name the short name a run selects with {@code -Dmemory.bench.prefixes}
   * @param query prepended to every query
   * @param document prepended to every candidate document
   */
  record EmbeddingPrefixes(String name, String query, String document) {

    /** The name and both strings, with control characters escaped so one log line shows them. */
    String describe() {
      return name + " query=\"" + escape(query) + "\" document=\"" + escape(document) + "\"";
    }

    private static String escape(String text) {
      return text.replace("\\", "\\\\").replace("\n", "\\n").replace("\t", "\\t");
    }
  }

  /**
   * Every text the embedder is given, with its prefix, in the order its key is added to {@code
   * keys}: each query (keyed by its id), then that query's documents (keyed by {@link #keyOf}).
   */
  static List<String> embeddingInputs(
      List<EvalSet.Query> queries, EmbeddingPrefixes prefixes, List<String> keys) {
    var texts = new ArrayList<String>();
    for (var query : queries) {
      keys.add(query.id());
      texts.add(prefixes.query() + query.text());
      query
          .documents()
          .forEach(
              (id, text) -> {
                keys.add(keyOf(query, id));
                texts.add(prefixes.document() + text);
              });
    }
    return texts;
  }

  /** Document ids repeat across queries, so the embedding cache is keyed by both. */
  private static String keyOf(EvalSet.Query query, String documentId) {
    return query.id() + '/' + documentId;
  }

  /**
   * One query's outcome under one configuration.
   *
   * @param returned the ids returned, best first
   * @param rerankCalls how many times the reranking stage answered for this query
   */
  record QueryOutcome(
      String query,
      int relevant,
      long found,
      double reciprocalRank,
      List<String> returned,
      long rerankCalls) {

    double recall() {
      return (double) found / relevant;
    }

    String row(String group, String configuration) {
      return String.join(
          "\t",
          group,
          configuration,
          query,
          Integer.toString(relevant),
          Long.toString(found),
          Double.toString(recall()),
          Double.toString(reciprocalRank),
          Long.toString(rerankCalls),
          String.join(",", returned));
    }
  }

  /** Mean recall@k and MRR over the queries, with each query's outcome and the stage's calls. */
  record Result(double recall, double mrr, List<QueryOutcome> perQuery, long rerankCalls) {}

  /**
   * Scores one configuration: each query in its own store, so no query's access writes reach
   * another.
   *
   * @param reranker the reranking stage, or {@code null} for none; it runs inside {@link
   *     MemoryStore}'s hybrid recall exactly as the facade wires it, over {@code k *
   *     rerankOverFetch} fused candidates, and the top {@code k} are scored
   */
  static Result evaluate(
      int dimension,
      List<EvalSet.Query> queries,
      Map<String, float[]> documentEmbeddings,
      Map<String, float[]> queryEmbeddings,
      RetrievalSettings settings,
      int k,
      CountingReranker reranker,
      int rerankOverFetch) {

    var recallSum = 0.0;
    var reciprocalRankSum = 0.0;
    var outcomes = new ArrayList<QueryOutcome>(queries.size());
    var totalCalls = 0L;

    for (var query : queries) {
      List<String> returned;
      var callsBefore = reranker == null ? 0L : reranker.calls();
      try (var store =
          new MemoryStore(
              new InMemoryDocumentStore(),
              new BruteForceVectorIndex(dimension),
              new Bm25TextIndex(),
              settings,
              reranker,
              rerankOverFetch)) {
        query
            .documents()
            .forEach(
                (id, text) ->
                    store.remember(
                        MemoryRecord.create(
                            id, SCOPE, MemoryType.SEMANTIC, text, Map.of(), query.timeOf(id)),
                        documentEmbeddings.get(keyOf(query, id))));

        returned =
            store
                .recall(
                    SCOPE,
                    query.text(),
                    queryEmbeddings.get(query.id()),
                    k,
                    MemoryFilter.any(),
                    query.askedAt())
                .stream()
                .map(MemoryRecord::id)
                .toList();
      }

      var calls = reranker == null ? 0L : reranker.calls() - callsBefore;
      totalCalls += calls;
      var found = returned.stream().filter(query.relevant()::contains).count();
      recallSum += (double) found / query.relevant().size();
      var reciprocalRank = 0.0;
      for (var i = 0; i < returned.size(); i++) {
        if (query.relevant().contains(returned.get(i))) {
          reciprocalRank = 1.0 / (i + 1);
          break;
        }
      }
      reciprocalRankSum += reciprocalRank;
      outcomes.add(
          new QueryOutcome(
              query.id(), query.relevant().size(), found, reciprocalRank, returned, calls));
    }
    return new Result(
        recallSum / queries.size(),
        reciprocalRankSum / queries.size(),
        List.copyOf(outcomes),
        totalCalls);
  }
}
