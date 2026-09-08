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
import com.integrallis.memory.api.query.ScoredId;
import com.integrallis.memory.bench.dataset.DatasetSource;
import com.integrallis.memory.bench.dataset.EvalSet;
import com.integrallis.memory.bench.dataset.LongMemEvalEvalSet;
import com.integrallis.memory.inference.ModelJarsEmbedder;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.vectors.VectorCollectionIndex;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * The gate the vectors index has to pass before it can be the default: how much exactness does it
 * cost?
 *
 * <p><b>Why this measurement needs no labels.</b> {@code BruteForceVectorIndex} scores every
 * candidate, so its top-k <em>is</em> the correct top-k by construction. Recall of the approximate
 * index against it is therefore a direct measurement of what the swap loses, with no judge, no gold
 * annotations and nothing to argue about. A downstream answer-quality comparison would be a weaker
 * instrument for this particular question: it would blend index error with reader error, and a
 * reader that happens to recover from a missing passage would hide the loss.
 *
 * <p><b>Published data, not ours.</b> Runs against a dataset from {@code DatasetSource} —
 * LongMemEval-S by default. {@code LabelledCorpus} is deliberately not used: it is a smoke test we
 * wrote, and it would score our own assumptions back to us.
 *
 * <p>Reports mean recall@k, the fraction of queries that were perfect, the worst query, and search
 * latency for both arms. The last matters because the whole trade is recall for speed — a recall
 * loss with no speed gain is not a trade, it is a regression, and at these corpus sizes it is a
 * real possibility worth being able to see.
 *
 * <pre>{@code
 * ./gradlew :memory-bench:run -PmainClass=com.integrallis.memory.bench.IndexRecallGate \
 *     -Dmemory.bench.dataset=longmemeval -Dmemory.bench.limit=200 -Dmemory.bench.k=10
 * }</pre>
 */
public final class IndexRecallGate {

  private static final String MODEL =
      "org.modeljars.huggingface:ggml-org.embeddinggemma-300m-gguf.q8_0:3.0.0-q8_0.1";

  private static final MemoryScope SCOPE = MemoryScope.of("bench", "subject");
  private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");

  private IndexRecallGate() {}

  public static void main(String[] args) {
    var datasetKey = System.getProperty("memory.bench.dataset", "longmemeval-s");
    var limit = Integer.getInteger("memory.bench.limit", 100);
    var k = Integer.getInteger("memory.bench.k", 10);

    EvalSet evalSet;
    try {
      var file = DatasetSource.named(datasetKey).resolve();
      evalSet =
          LongMemEvalEvalSet.load(
              file,
              Integer.getInteger("memory.bench.offset", 0),
              limit,
              System.getProperty("memory.bench.questionType"));
    } catch (RuntimeException e) {
      System.out.println("Dataset unavailable, nothing to measure: " + e.getMessage());
      System.out.println("Offline datasets: " + DatasetSource.availableOffline());
      return;
    }

    ModelJarsEmbedder embedder;
    try {
      embedder = ModelJarsEmbedder.open(MODEL);
    } catch (RuntimeException e) {
      System.out.println("Embedding model unavailable, nothing to measure: " + e.getMessage());
      return;
    }

    try (embedder) {
      var queries = evalSet.queries();
      System.out.printf(
          "Index recall gate — dataset %s, %d queries, k=%d, model %d-d%n",
          datasetKey, queries.size(), k, embedder.dimension());
      System.out.println("Ground truth is brute force, which is exact by construction.\n");

      var keys = new ArrayList<String>();
      var texts = new ArrayList<String>();
      for (var query : queries) {
        keys.add(query.id());
        texts.add(query.text());
        query
            .documents()
            .forEach(
                (id, text) -> {
                  keys.add(query.id() + "/" + id);
                  texts.add(text);
                });
      }
      var started = Instant.now();
      var cache = EmbeddingCache.open(MODEL, embedder.dimension());
      var vectors = cache.embedAll(texts, embedder);
      var embeddings = new LinkedHashMap<String, float[]>();
      for (var i = 0; i < keys.size(); i++) {
        embeddings.put(keys.get(i), vectors.get(i));
      }
      System.out.printf(
          "Embedded %d texts in %ds (%d reused)%n%n",
          texts.size(), Duration.between(started, Instant.now()).toSeconds(), cache.loadedCount());

      var totalRecall = 0.0;
      var perfect = 0;
      var measured = 0;
      var worst = 1.0;
      var worstQuery = "";
      var bruteNanos = 0L;
      var annNanos = 0L;

      for (var query : queries) {
        if (query.documents().size() <= k) {
          // Every document fits in k, so both indexes must return all of them and the comparison
          // measures nothing. Skipped and reported rather than counted as a perfect score, which
          // would inflate the mean with queries that could not have failed.
          continue;
        }
        var queryVector = embeddings.get(query.id());
        if (queryVector == null) {
          continue;
        }

        try (var brute = new BruteForceVectorIndex(embedder.dimension());
            var ann = VectorCollectionIndex.inMemory(embedder.dimension())) {
          for (var entry : query.documents().entrySet()) {
            var vector = embeddings.get(query.id() + "/" + entry.getKey());
            if (vector == null) {
              continue;
            }
            var record =
                MemoryRecord.create(
                    entry.getKey(), SCOPE, MemoryType.SEMANTIC, entry.getValue(), Map.of(), T0);
            brute.upsert(record, vector);
            ann.upsert(record, vector);
          }
          brute.commit();
          ann.commit();

          var before = System.nanoTime();
          var exact = ids(brute.search(queryVector, k, MemoryFilter.any()));
          bruteNanos += System.nanoTime() - before;

          before = System.nanoTime();
          var approximate = ids(ann.search(queryVector, k, MemoryFilter.any()));
          annNanos += System.nanoTime() - before;

          if (exact.isEmpty()) {
            continue;
          }
          var hits = 0;
          for (var id : approximate) {
            if (exact.contains(id)) {
              hits++;
            }
          }
          var recall = (double) hits / exact.size();
          totalRecall += recall;
          measured++;
          if (recall >= 1.0) {
            perfect++;
          }
          if (recall < worst) {
            worst = recall;
            worstQuery = query.id();
          }
        }
      }

      if (measured == 0) {
        System.out.println(
            "No query had more than k documents, so nothing could be measured. Raise the corpus"
                + " size or lower k — a gate that cannot fail has not been passed.");
        return;
      }

      System.out.printf("Queries measured           %d of %d%n", measured, queries.size());
      System.out.printf("Mean recall@%-14d %.4f%n", k, totalRecall / measured);
      System.out.printf(
          "Perfect queries            %d (%.1f%%)%n", perfect, 100.0 * perfect / measured);
      System.out.printf("Worst query                %.4f  (%s)%n", worst, worstQuery);
      System.out.printf("Search latency, brute      %.3f ms/query%n", millis(bruteNanos, measured));
      System.out.printf("Search latency, vectors    %.3f ms/query%n", millis(annNanos, measured));
      System.out.println();
      System.out.println(
          "Recall below 1.0 is exactness given up. Whether that is acceptable is a product"
              + " decision, not a benchmark's — this reports the price, it does not pay it.");
    }
  }

  private static LinkedHashSet<String> ids(List<ScoredId> hits) {
    var out = new LinkedHashSet<String>(hits.size());
    hits.forEach(hit -> out.add(hit.id()));
    return out;
  }

  private static double millis(long nanos, int queries) {
    return nanos / 1_000_000.0 / queries;
  }
}
