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
import com.integrallis.models.backend.purejava.bert.BertConfig;
import com.integrallis.models.backend.purejava.deberta.DebertaV2Config;
import com.integrallis.models.backend.purejava.gguf.GgufParser;
import com.integrallis.models.backend.purejava.tokenizer.DebertaV2Tokenizer;
import com.integrallis.models.backend.purejava.tokenizer.GgufTokenizer;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.foreign.Arena;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.ToIntBiFunction;

/**
 * Counts how many recorded reranker pairs exceed each reranker's window (#134 S3).
 *
 * <p>Both pure-Java rerankers truncate an over-long pair silently, longest side first, to the
 * model's window: {@code GgufTokenizer.encodePair} with the GGUF context length for MiniLM-L6, and
 * {@code DebertaV2Tokenizer.encodePair} with {@code max_position_embeddings} for mxbai (models
 * 0.5.12). Nothing reports it, so the rate is measured here: each pair is encoded by the model's
 * own tokenizer with an unbounded budget, and its length compared with the window the runtime
 * applies.
 *
 * <p>Run with {@code ./gradlew :memory-bench:rerankWindowProbe --args="<pairs.jsonl> <minilm.gguf>
 * <mxbai directory>"}, where the pairs come from a sweep run with {@code
 * -Dmemory.bench.rerankPairs}. Reading the runtime's tokenizer classes directly is a harness-only
 * dependency; nothing the library publishes uses them.
 */
public final class RerankWindowProbe {

  private static final ObjectMapper JSON = new ObjectMapper();

  /**
   * One configuration's count.
   *
   * @param longest the longest untruncated pair, in tokens including the three specials
   */
  record Tally(
      long pairs, long overWindow, long queries, long queriesWithOverWindow, int longest) {}

  private RerankWindowProbe() {}

  /** Tallies recorded pair lines by configuration under one length function and window. */
  static Map<String, Tally> tally(
      List<String> lines, ToIntBiFunction<String, String> pairLength, int window) {
    record Acc(long[] counts, Set<String> queries, Set<String> touched, int[] longest) {}
    var by = new LinkedHashMap<String, Acc>();
    for (var line : lines) {
      if (line.isBlank()) {
        continue;
      }
      Map<?, ?> pair;
      try {
        pair = JSON.readValue(line, Map.class);
      } catch (IOException e) {
        throw new UncheckedIOException("unreadable pair line", e);
      }
      var configuration = (String) pair.get("configuration");
      var query = (String) pair.get("query");
      var length = pairLength.applyAsInt(query, (String) pair.get("document"));
      var acc =
          by.computeIfAbsent(
              configuration,
              c -> new Acc(new long[2], new HashSet<>(), new HashSet<>(), new int[1]));
      acc.counts()[0]++;
      acc.queries().add(query);
      acc.longest()[0] = Math.max(acc.longest()[0], length);
      if (length > window) {
        acc.counts()[1]++;
        acc.touched().add(query);
      }
    }
    var out = new LinkedHashMap<String, Tally>();
    by.forEach(
        (configuration, acc) ->
            out.put(
                configuration,
                new Tally(
                    acc.counts()[0],
                    acc.counts()[1],
                    acc.queries().size(),
                    acc.touched().size(),
                    acc.longest()[0])));
    return out;
  }

  public static void main(String[] args) throws IOException {
    if (args.length != 3) {
      throw new IllegalArgumentException("usage: <pairs.jsonl> <minilm.gguf> <mxbai directory>");
    }
    var lines = Files.readAllLines(Path.of(args[0]));
    try (var arena = Arena.ofConfined()) {
      var gguf = GgufParser.parse(Path.of(args[1]), arena);
      var miniWindow = BertConfig.fromMetadata(gguf.metadata()).contextLength();
      var miniTokenizer = GgufTokenizer.fromMetadata(gguf.metadata());
      report(
          "minilm-l6-rerank",
          tally(
              lines,
              (q, d) -> miniTokenizer.encodePair(q, d, Integer.MAX_VALUE).tokens().length,
              miniWindow),
          miniWindow);
    }
    var mxbai = Path.of(args[2]);
    var debertaWindow = DebertaV2Config.parse(mxbai.resolve("config.json")).maxPositions();
    var debertaTokenizer =
        DebertaV2Tokenizer.fromJson(mxbai.resolve("tokenizer.json"), Integer.MAX_VALUE);
    report(
        "mxbai-rerank-xsmall",
        tally(lines, (q, d) -> debertaTokenizer.encodePair(q, d).tokens().length, debertaWindow),
        debertaWindow);
  }

  private static void report(String model, Map<String, Tally> tallies, int window) {
    tallies.forEach(
        (configuration, t) ->
            System.out.printf(
                "window %s window=%d configuration=%s pairs=%d overWindow=%d rate=%.4f"
                    + " queries=%d queriesWithOverWindow=%d longest=%d%n",
                model,
                window,
                configuration,
                t.pairs(),
                t.overWindow(),
                t.pairs() == 0 ? 0.0 : (double) t.overWindow() / t.pairs(),
                t.queries(),
                t.queriesWithOverWindow(),
                t.longest()));
  }
}
