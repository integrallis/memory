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
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.vectors.VectorCollectionIndex;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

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

  /**
   * MiniLM by default, not the measured-best embedder — deliberately.
   *
   * <p>This gate asks a geometric question: how much of the exact top-k does an approximate index
   * miss? Answering it needs a lot of vectors in one index, and embedding LongMemEval-S with
   * embeddinggemma took 30 minutes to reach 3% of the corpus — a seventeen-hour gate is a gate
   * nobody runs, and one nobody runs answers nothing. MiniLM is small and fast and produces a real
   * vector space to search.
   *
   * <p><b>Stated with the result, because it is a caveat and not a detail:</b> ANN recall depends
   * on the geometry of the space, so a number measured at 384-d MiniLM does not transfer unchanged
   * to 768-d gemma. Override with {@code -Dmemory.bench.model} to run the production embedder when
   * the answer needs to be exact about production.
   */
  private static final String DEFAULT_MODEL =
      "org.modeljars.huggingface:second-state.all-minilm-l6-v2-embedding-gguf.q4_k_m:2.0.0-q4_k_m.2";

  private static final MemoryScope SCOPE = MemoryScope.of("bench", "subject");
  private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");

  private IndexRecallGate() {}

  /**
   * The local embedder {@code memory.bench.model} names (#255); unset, MiniLM-L6.
   *
   * @param configured the property's value, or {@code null} when unset
   */
  static com.integrallis.memory.inference.ModelRef model(String configured) {
    return BenchModels.localOnly(
        BenchModels.resolve(
            "memory.bench.model", configured, DEFAULT_MODEL, DatasetSweep.shortNames()));
  }

  public static void main(String[] args) {
    var datasetKey = System.getProperty("memory.bench.dataset", "longmemeval-s");
    var limit = Integer.getInteger("memory.bench.limit", 100);
    var k = Integer.getInteger("memory.bench.k", 10);
    var model = model(System.getProperty("memory.bench.model")).id();
    // One worker by default, not four. Each ParallelEmbedder worker drives its own gguf thread
    // pool, so four workers on this machine meant 4 x 12 = 48 native threads over 6 physical
    // cores -- the exact thread-thrash the working agreement already records ("800% of six cores
    // went to doing nothing"), reproduced with the same arithmetic on the same hardware. Total
    // native threads is what has to stay near the core count, not worker count; raise this only
    // together with -Dvectors.gguf.threads so the product still fits.
    var workers = Integer.getInteger("memory.bench.embedderWorkers", 1);
    // Repeats rebuild the index and re-run every query. Embedding is not repeated: it is
    // deterministic and it is the expensive half, so the run pays for it once. What repeats
    // actually probe is index construction -- a graph built under different thread interleavings
    // is not the same graph -- which is the only place run-to-run variance can enter.
    var repeats = Math.max(1, Integer.getInteger("memory.bench.repeats", 1));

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

    ParallelEmbedder embedder;
    try {
      // ParallelEmbedder, not ModelJarsEmbedder: it shortens an over-long passage to fit and
      // counts how often it had to. The raw embedder throws instead, and on this corpus that
      // killed a 31-minute run outright -- the same failure the working agreement already records
      // as having silently cost two whole datasets.
      embedder = ParallelEmbedder.open(model, workers);
    } catch (RuntimeException e) {
      System.out.println("Embedding model unavailable, nothing to measure: " + e.getMessage());
      return;
    }

    try (embedder) {
      var queries = evalSet.queries();
      System.out.printf(
          "Index recall gate — dataset %s, %d queries, k=%d, model %d-d%n",
          datasetKey, queries.size(), k, embedder.dimension());
      System.out.printf("Embedder: %s%n", model);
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
      var cache = EmbeddingCache.open(model, embedder.dimension());
      var alreadyCached = cache.cachedCount(texts);
      var distinct = Set.copyOf(texts).size();
      System.out.printf(
          "Resuming: %d of %d distinct texts already embedded, %d to compute%n",
          alreadyCached, distinct, distinct - alreadyCached);
      var vectors = cache.embedAll(texts, embedder);
      var embeddings = new LinkedHashMap<String, float[]>();
      for (var i = 0; i < keys.size(); i++) {
        embeddings.put(keys.get(i), vectors.get(i));
      }
      System.out.printf(
          "Embedded %d texts in %ds (%d reused)%n",
          texts.size(), Duration.between(started, Instant.now()).toSeconds(), cache.loadedCount());
      if (embedder.truncatedCount() > 0) {
        // Reported, never swallowed: a passage cut short is a different vector than the whole one,
        // and both indexes see the same cut, so it does not bias the comparison -- but it changes
        // what corpus was measured and that has to be on the record.
        System.out.printf(
            "%d texts exceeded the model's context window and were shortened to fit%n",
            embedder.truncatedCount());
      }
      System.out.println();

      // One index over every document from every query, not one index per query.
      //
      // Per-query corpora on this dataset are a few hundred vectors, and an approximate index over
      // a few hundred vectors is effectively exact -- the measurement would report a reassuring
      // 1.000 that says nothing about the regime the product runs in. A memory store holds
      // everything at once anyway, so pooling is both the harder test and the more honest one.
      var corpus = new LinkedHashMap<String, float[]>();
      var contents = new LinkedHashMap<String, String>();
      for (var query : queries) {
        query
            .documents()
            .forEach(
                (id, text) -> {
                  var key = query.id() + "/" + id;
                  var vector = embeddings.get(key);
                  if (vector != null) {
                    corpus.put(key, vector);
                    contents.put(key, text);
                  }
                });
      }
      if (corpus.size() <= k) {
        System.out.printf(
            "Corpus is %d vectors, at or below k=%d, so both indexes must return all of them and"
                + " nothing can be measured. A gate that cannot fail has not been passed.%n",
            corpus.size(), k);
        return;
      }

      // Per-query results, checkpointed as they are produced. The working agreement's rule about
      // long runs: "Checkpoint per sample; record a failed question as a failure and continue;
      // report the count beside the result so a damaged run cannot be mistaken for a clean one."
      // Embedding already resumes through the cache; this is the other half, so a kill during
      // measurement does not discard what was measured.
      var checkpointFile =
          java.nio.file.Path.of(
                  System.getProperty("memory.bench.checkpointDir", "../memory-datasets/cache"))
              .resolve(
                  "index-recall-"
                      + datasetKey
                      + "-k"
                      + k
                      + "-off"
                      + Integer.getInteger("memory.bench.offset", 0)
                      + ".tsv");
      var done = readCheckpoint(checkpointFile);
      if (!done.isEmpty()) {
        // Counted as query-runs, which is what a repeat-prefixed key actually is. An earlier
        // version printed the raw line count and so reported 25 queries "already measured" from a
        // file whose keys no format in use could match -- a resume message for a resume that did
        // not happen.
        System.out.printf(
            "Checkpoint holds %d query-runs from a previous run of this slice (%s)%n",
            done.size(), checkpointFile.getFileName());
      }

      var recallPerRepeat = new java.util.ArrayList<Double>(repeats);
      var perfectPerRepeat = new java.util.ArrayList<Integer>(repeats);
      var worstOverall = 1.0;
      var worstQuery = "";
      var measured = 0;
      var bruteNanos = 0L;
      var annNanos = 0L;
      var resumed = 0;

      for (var repeat = 1; repeat <= repeats; repeat++) {
        var totalRecall = 0.0;
        var perfect = 0;
        var inThisRepeat = 0;

        try (var brute = new BruteForceVectorIndex(embedder.dimension());
            var ann = VectorCollectionIndex.inMemory(embedder.dimension())) {
          var buildStarted = Instant.now();
          for (var entry : corpus.entrySet()) {
            var record =
                MemoryRecord.create(
                    entry.getKey(),
                    SCOPE,
                    MemoryType.SEMANTIC,
                    contents.get(entry.getKey()),
                    Map.of(),
                    T0);
            brute.upsert(record, entry.getValue());
            ann.upsert(record, entry.getValue());
          }
          brute.commit();
          ann.commit();
          System.out.printf(
              "Repeat %d/%d — indexed %d vectors into both arms in %ds%n",
              repeat,
              repeats,
              corpus.size(),
              Duration.between(buildStarted, Instant.now()).toSeconds());

          for (var query : queries) {
            var queryVector = embeddings.get(query.id());
            if (queryVector == null) {
              continue;
            }
            var checkpointKey = repeat + "/" + query.id();
            var recorded = done.get(checkpointKey);
            if (recorded != null) {
              totalRecall += recorded;
              inThisRepeat++;
              if (recorded >= 1.0) {
                perfect++;
              }
              if (recorded < worstOverall) {
                worstOverall = recorded;
                worstQuery = query.id();
              }
              resumed++;
              continue;
            }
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
            inThisRepeat++;
            if (recall >= 1.0) {
              perfect++;
            }
            if (recall < worstOverall) {
              worstOverall = recall;
              worstQuery = query.id();
            }
            appendCheckpoint(checkpointFile, checkpointKey, recall);
          }
        }
        if (inThisRepeat > 0) {
          recallPerRepeat.add(totalRecall / inThisRepeat);
          perfectPerRepeat.add(perfect);
          measured = inThisRepeat;
        }
      }

      if (measured == 0) {
        System.out.println("No query could be scored; nothing was measured.");
        return;
      }

      var meanRecall =
          recallPerRepeat.stream().mapToDouble(Double::doubleValue).average().orElse(0);
      var minRecall = recallPerRepeat.stream().mapToDouble(Double::doubleValue).min().orElse(0);
      var maxRecall = recallPerRepeat.stream().mapToDouble(Double::doubleValue).max().orElse(0);

      System.out.printf("%nCorpus                     %d vectors%n", corpus.size());
      System.out.printf("Embedder                   %s (%d-d)%n", model, embedder.dimension());
      System.out.printf(
          "Queries measured           %d of %d, x%d repeats%s%n",
          measured,
          queries.size(),
          repeats,
          resumed > 0 ? " (" + resumed + " query-runs resumed)" : "");
      System.out.printf("Mean recall@%-14d %.4f%n", k, meanRecall);
      if (repeats > 1) {
        // The spread is the point of repeating. A margin smaller than it is not a finding, and
        // this project's rule is that no sub-point margin survives a single run.
        System.out.printf(
            "  across repeats           min %.4f  max %.4f  spread %.4f%n",
            minRecall, maxRecall, maxRecall - minRecall);
        System.out.printf("  per repeat               %s%n", recallPerRepeat);
      }
      System.out.printf(
          "Perfect queries            %s of %d per repeat%n", perfectPerRepeat, measured);
      System.out.printf("Worst query, any repeat    %.4f  (%s)%n", worstOverall, worstQuery);
      var timed = (measured * repeats) - resumed;
      if (timed > 0) {
        System.out.printf("Search latency, brute      %.3f ms/query%n", millis(bruteNanos, timed));
        System.out.printf("Search latency, vectors    %.3f ms/query%n", millis(annNanos, timed));
      } else {
        System.out.println("Search latency             not measured — every run was resumed");
      }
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

  /** Query id to recall, from a previous run of the same dataset and k. */
  private static Map<String, Double> readCheckpoint(java.nio.file.Path file) {
    if (!java.nio.file.Files.isRegularFile(file)) {
      return new LinkedHashMap<>();
    }
    var out = new LinkedHashMap<String, Double>();
    try {
      for (var line : java.nio.file.Files.readAllLines(file)) {
        var tab = line.indexOf('\t');
        if (tab <= 0) {
          continue;
        }
        try {
          out.put(line.substring(0, tab), Double.parseDouble(line.substring(tab + 1)));
        } catch (NumberFormatException malformed) {
          // A torn last line from a kill mid-write. Skipped: the query simply gets re-measured,
          // which is cheap, and refusing to read the file would throw away every good line in it.
        }
      }
    } catch (java.io.IOException unreadable) {
      return new LinkedHashMap<>();
    }
    return out;
  }

  /** Appends one result, flushed, so a kill costs at most the query in flight. */
  private static void appendCheckpoint(java.nio.file.Path file, String queryId, double recall) {
    try {
      if (file.getParent() != null) {
        java.nio.file.Files.createDirectories(file.getParent());
      }
      java.nio.file.Files.writeString(
          file,
          queryId + "\t" + recall + System.lineSeparator(),
          java.nio.file.StandardOpenOption.CREATE,
          java.nio.file.StandardOpenOption.APPEND);
    } catch (java.io.IOException e) {
      // Never fails the measurement it was describing: losing a checkpoint line costs a re-run of
      // one query, losing the run costs everything before it.
      System.out.println("checkpoint write failed for " + queryId + ": " + e.getMessage());
    }
  }

  private static double millis(long nanos, int queries) {
    return nanos / 1_000_000.0 / queries;
  }
}
