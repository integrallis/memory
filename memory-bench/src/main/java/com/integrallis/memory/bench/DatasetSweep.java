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
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.bench.dataset.DatasetSource;
import com.integrallis.memory.bench.dataset.EvalSet;
import com.integrallis.memory.bench.dataset.LongMemEvalEvalSet;
import com.integrallis.memory.bench.dataset.MusiqueEvalSet;
import com.integrallis.memory.bench.dataset.SupportingFactsEvalSet;
import com.integrallis.memory.core.MemoryStore;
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
              "org.modeljars.huggingface:qwen.qwen3-embedding-0.6b-gguf.q8_0:3.0.0-q8_0.2");

  private static final String DEFAULT_MODEL = "minilm-l6";
  private static final MemoryScope SCOPE = MemoryScope.of("bench", "eval");

  private DatasetSweep() {}

  public static void main(String[] args) {
    var datasetKey = System.getProperty("memory.bench.dataset", "musique");
    var modelKey = System.getProperty("memory.bench.model", DEFAULT_MODEL);
    var modelCoordinate = MODELS.getOrDefault(modelKey, modelKey);
    var limit = Integer.getInteger("memory.bench.limit", 200);
    var k = Integer.getInteger("memory.bench.k", 5);

    Map<String, List<Ablations.Case>> groups;
    EvalSet evalSet;
    try {
      groups = Ablations.select(args);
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
          modelCoordinate.startsWith("openai:")
              ? OpenAiEmbedder.open(modelCoordinate.substring("openai:".length()))
              : ParallelEmbedder.open(modelCoordinate, workers);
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

      // Embedding dominates the run and does not depend on any setting, so it happens once and is
      // reused across every configuration. Re-encoding identical text per configuration would turn
      // a comparison that takes seconds into one that takes hours.
      var started = Instant.now();
      // One batched call rather than one per text: the model's fixed cost is paid once, which is
      // the difference between a sweep that finishes and one that does not.
      var texts = new ArrayList<String>();
      var keys = new ArrayList<String>();
      for (var query : queries) {
        keys.add(query.id());
        texts.add(query.text());
        query
            .documents()
            .forEach(
                (id, text) -> {
                  keys.add(keyOf(query, id));
                  texts.add(text);
                });
      }
      var cache = EmbeddingCache.open(modelCoordinate, embedder.dimension());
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

      groups.forEach(
          (name, cases) -> {
            System.out.println(name);
            System.out.println("  configuration          recall@k      MRR   settings");
            for (var ablation : cases) {
              var result =
                  evaluate(
                      embedder.dimension(),
                      queries,
                      documentEmbeddings,
                      queryEmbeddings,
                      ablation.settings(),
                      k);
              System.out.printf(
                  "  %-20s     %6.3f   %6.3f   %s%n",
                  ablation.name(), result.recall(), result.mrr(), ablation.settings().describe());
            }
            System.out.println();
          });
    }
  }

  private static EvalSet load(String key, Path file, int limit) {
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

  /** Document ids repeat across queries, so the embedding cache is keyed by both. */
  private static String keyOf(EvalSet.Query query, String documentId) {
    return query.id() + '/' + documentId;
  }

  private record Result(double recall, double mrr) {}

  private static Result evaluate(
      int dimension,
      List<EvalSet.Query> queries,
      Map<String, float[]> documentEmbeddings,
      Map<String, float[]> queryEmbeddings,
      RetrievalSettings settings,
      int k) {

    var recallSum = 0.0;
    var reciprocalRankSum = 0.0;

    for (var query : queries) {
      List<String> returned;
      try (var store =
          new MemoryStore(
              new InMemoryDocumentStore(),
              new BruteForceVectorIndex(dimension),
              new Bm25TextIndex(),
              settings)) {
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

      var found = returned.stream().filter(query.relevant()::contains).count();
      recallSum += (double) found / query.relevant().size();
      for (var i = 0; i < returned.size(); i++) {
        if (query.relevant().contains(returned.get(i))) {
          reciprocalRankSum += 1.0 / (i + 1);
          break;
        }
      }
    }
    return new Result(recallSum / queries.size(), reciprocalRankSum / queries.size());
  }
}
