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

import com.fasterxml.jackson.databind.ObjectMapper;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.store.VectorIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.vectors.VectorCollectionIndex;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

/** Full native GIST vectors through the shipped adapters, with retained per-query observations. */
public final class PublishedVectorRecall {
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final MemoryScope SCOPE = MemoryScope.of("bench", "gist");
  private static final Instant AT = Instant.parse("2026-01-01T00:00:00Z");

  private PublishedVectorRecall() {}

  /**
   * Runs one fresh fork of the frozen million-vector protocol.
   *
   * @param args arm (brute or hnsw), train matrix, query matrix, new output directory, source SHA
   * @throws Exception if the full native population or output cannot be read or measured
   */
  public static void main(String[] args) throws Exception {
    if (args.length != 5)
      throw new IllegalArgumentException("arm train queries output source-sha required");
    run(
        args[0],
        Path.of(args[1]),
        Path.of(args[2]),
        Path.of(args[3]),
        1_000_000,
        1_000,
        960,
        20,
        args[4]);
  }

  static void run(
      String arm,
      Path train,
      Path queries,
      Path output,
      int rows,
      int queryRows,
      int dimension,
      int warmups,
      String sourceCommit)
      throws Exception {
    if (!arm.equals("brute") && !arm.equals("hnsw"))
      throw new IllegalArgumentException("arm must be brute or hnsw");
    if (rows < 40
        || queryRows < 1
        || warmups < 1
        || warmups > queryRows
        || !sourceCommit.matches("[a-f0-9]{40}"))
      throw new IllegalArgumentException("invalid population, warmup or source SHA");
    if (Files.exists(output)) throw new IllegalArgumentException("output must not exist");
    Files.createDirectories(output);
    var report = new LinkedHashMap<String, Object>();
    report.put(
        "kind",
        rows == 1_000_000 && queryRows == 1_000 && dimension == 960
            ? "published-million-vector"
            : "synthetic-control");
    report.put("arm", arm);
    report.put("sourceCommit", sourceCommit);
    report.put("startedUtc", Instant.now().toString());
    report.put("rows", rows);
    report.put("queries", queryRows);
    report.put("dimension", dimension);
    report.put("metric", "COSINE");
    report.put("warmupQueries", warmups);
    report.put("trainSha256", sha(train));
    report.put("queriesSha256", sha(queries));
    report.put("jvmArgs", ManagementFactory.getRuntimeMXBean().getInputArguments());
    report.put("javaVersion", System.getProperty("java.runtime.version"));
    report.put("maxHeapBytes", Runtime.getRuntime().maxMemory());
    write(output.resolve("partial.json"), report);
    var configuration = RecallIndexConfiguration.parse("hnsw");
    Files.writeString(
        output.resolve("configuration.txt"),
        arm.equals("brute")
            ? "index=BruteForceVectorIndex; metric=COSINE; exact full scan; ties=id\n"
            : configuration.describe(dimension, 10) + configuration.describe(dimension, 40));
    var heap = new ArrayList<Map<String, Object>>();
    var zeroTrainRows = new ArrayList<Integer>();
    var zeroQueryRows = new ArrayList<Integer>();
    try (var corpus = PublishedVectorMatrix.open(train, rows, dimension);
        var questions = PublishedVectorMatrix.open(queries, queryRows, dimension);
        VectorIndex index =
            arm.equals("brute")
                ? new BruteForceVectorIndex(dimension)
                : VectorCollectionIndex.over(configuration.open(dimension), dimension)) {
      long buildStart = System.nanoTime();
      for (int row = 0; row < rows; row++) {
        var vector = corpus.row(row);
        if (isZero(vector)) zeroTrainRows.add(row);
        index.upsert(
            MemoryRecord.create(
                id(row), SCOPE, MemoryType.SEMANTIC, "published vector " + row, Map.of(), AT),
            vector);
        if ((row + 1) % 10_000 == 0 || row + 1 == rows) {
          heap.add(heap("ingest", row + 1));
          System.out.println(arm + " ingested " + (row + 1) + "/" + rows);
        }
      }
      report.put("ingestionNanos", System.nanoTime() - buildStart);
      long commitStart = System.nanoTime();
      index.commit();
      report.put("commitNanos", System.nanoTime() - commitStart);
      report.put("indexed", index.size());
      if (index.size() != rows) throw new IllegalStateException("index population differs");
      heap.add(heap("committed", rows));
      write(output.resolve("partial.json"), report);
      for (int q = 0; q < warmups; q++) {
        var vector = questions.row(q);
        for (int k : new int[] {10, 40})
          requireHits(index.search(vector, k, MemoryFilter.any()), k, rows);
      }
      try (var observations =
          Files.newBufferedWriter(output.resolve("queries.jsonl"), StandardOpenOption.CREATE_NEW)) {
        for (int q = 0; q < queryRows; q++) {
          var vector = questions.row(q);
          if (isZero(vector)) zeroQueryRows.add(q);
          for (int k : new int[] {10, 40}) {
            long start = System.nanoTime();
            var hits = index.search(vector, k, MemoryFilter.any());
            long nanos = System.nanoTime() - start;
            requireHits(hits, k, rows);
            observations.write(
                JSON.writeValueAsString(
                    Map.of("query", q, "k", k, "searchNanos", nanos, "hits", hits)));
            observations.newLine();
          }
          if ((q + 1) % 20 == 0 || q + 1 == queryRows) {
            observations.flush();
            heap.add(heap("query", q + 1));
            System.out.println(arm + " queried " + (q + 1) + "/" + queryRows);
          }
        }
      }
    }
    report.put("heapSamples", heap);
    report.put("zeroTrainRows", zeroTrainRows);
    report.put("zeroQueryRows", zeroQueryRows);
    report.put("observationsSha256", sha(output.resolve("queries.jsonl")));
    report.put("configurationSha256", sha(output.resolve("configuration.txt")));
    report.put("finishedUtc", Instant.now().toString());
    report.put("status", "complete");
    write(output.resolve("result.json"), report);
  }

  private static boolean isZero(float[] vector) {
    for (float value : vector) if (value != 0) return false;
    return true;
  }

  private static Map<String, Object> heap(String phase, int count) {
    return Map.of(
        "phase",
        phase,
        "count",
        count,
        "usedBytes",
        ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed());
  }

  private static String id(int row) {
    return String.format(java.util.Locale.ROOT, "gist-%07d", row);
  }

  private static void requireHits(
      java.util.List<com.integrallis.memory.api.query.ScoredId> hits, int k, int rows) {
    if (hits.size() != k
        || hits.stream().map(com.integrallis.memory.api.query.ScoredId::id).distinct().count() != k)
      throw new IllegalStateException("incomplete or repeated hits");
    for (var hit : hits) {
      if (!hit.id().matches("gist-[0-9]{7}") || Integer.parseInt(hit.id().substring(5)) >= rows)
        throw new IllegalStateException("unknown result id");
    }
  }

  private static String sha(Path path) throws Exception {
    try (var input = Files.newInputStream(path)) {
      var digest = MessageDigest.getInstance("SHA-256");
      byte[] buffer = new byte[1 << 20];
      int count;
      while ((count = input.read(buffer)) != -1) digest.update(buffer, 0, count);
      return HexFormat.of().formatHex(digest.digest());
    }
  }

  private static void write(Path file, Map<String, Object> value) throws Exception {
    Files.writeString(file, JSON.writerWithDefaultPrettyPrinter().writeValueAsString(value) + "\n");
  }
}
