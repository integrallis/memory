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

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Does a stored record's SIZE cost accuracy on the SEMANTIC channel, as it does on the lexical one?
 *
 * <p>E51 and E53 measured, on five in-context-learning sources and four prose haystacks, that at a
 * fixed token budget retrieval degrades as records grow, and that the 1,000-token chunk every
 * "chunks" arm here has used sits at the wrong end of that curve. Both were measured with BM25, and
 * both therefore carry the same caveat: <b>they are lexical-channel results</b>. The default this
 * project ships is a hybrid whose semantic side is an in-process embedder, and there is a plausible
 * story in which dense vectors behave differently — averaging a long record's meaning could either
 * blur the useful line beyond recovery or summarise the neighbourhood usefully. Nothing decides
 * between those two stories except measuring, so this measures.
 *
 * <p>The protocol mirrors {@code icl_granularity.py} exactly so that the two results subtract. The
 * data is one exported ICL sample: a few thousand labelled one-line examples, and a hundred new
 * utterances whose gold answer is a class. Records are built by packing consecutive examples until
 * a token target is reached, k is derived from a fixed token budget rather than held constant, and
 * the score is <b>best-in-record</b> — the label of the most similar single example inside whatever
 * was retrieved. That was written as an upper bound on any reader and E56 measured it to be a
 * <b>lower</b> one: gpt-4o-mini beats it by 0.11 to 0.25 on the same evidence, because it ranks
 * within the retrieved set using the very similarity the index already applied. The size penalty
 * survives that correction — E56 measures the same magnitude with a real reader — but the reasoning
 * behind it does not, so read this column as a floor and treat recovery as settled by E56 rather
 * than by the definition of the metric.
 *
 * <p>Holding k constant instead of the budget is the version of this sweep that reports the
 * opposite result, because it hands the largest records sixty times the prompt. It is offered as
 * {@code -Dmemory.bench.fixedK} for exactly that comparison, and for no other purpose.
 *
 * <pre>
 *   ./gradlew :memory-bench:recordSizeSweep \
 *       -Dmemory.bench.icl=/path/icl_banking77.json \
 *       -Dmemory.bench.sizes=16,64,256,1000 -Dmemory.bench.budget=1000
 * </pre>
 */
public final class RecordSizeSweep {

  private static final String GEMMA =
      "org.modeljars.huggingface:ggml-org.embeddinggemma-300m-gguf.q8_0:3.0.0-q8_0.1";

  private RecordSizeSweep() {}

  /**
   * The local embedder {@code memory.bench.model} names (#255); unset, EmbeddingGemma 300M.
   *
   * @param configured the property's value, or {@code null} when unset
   */
  static com.integrallis.memory.inference.ModelRef model(String configured) {
    return BenchModels.localOnly(
        BenchModels.resolve("memory.bench.model", configured, GEMMA, DatasetSweep.shortNames()));
  }

  /** One labelled example: the utterance that is indexed and the class that answers it. */
  private record Example(String text, String label) {}

  /** One question and the class it should be answered with. */
  private record Question(String text, String gold) {}

  public static void main(String[] args) throws IOException {
    var source = System.getProperty("memory.bench.icl");
    if (source == null || source.isBlank()) {
      System.out.println(
          "set -Dmemory.bench.icl=<exported sample>.json (see harness/export_icl.py)");
      return;
    }
    var sizes =
        Arrays.stream(System.getProperty("memory.bench.sizes", "16,64,256,1000").split(","))
            .map(String::trim)
            .filter(s -> !s.isEmpty())
            .map(Integer::parseInt)
            .toList();
    var budget = Integer.getInteger("memory.bench.budget", 1000);
    var fixedK = Integer.getInteger("memory.bench.fixedK", 0);
    var model = model(System.getProperty("memory.bench.model")).id();
    var workers =
        Integer.getInteger(
            "memory.bench.embedWorkers",
            Math.max(1, Runtime.getRuntime().availableProcessors() / 3));

    var json = Files.readString(Path.of(source), StandardCharsets.UTF_8);
    var examples = parseExamples(json);
    var questions = parseQuestions(json);
    if (examples.isEmpty() || questions.isEmpty()) {
      System.out.println(
          "nothing to measure: "
              + examples.size()
              + " examples, "
              + questions.size()
              + " questions");
      return;
    }

    CloseableEmbedder embedder;
    try {
      embedder = ParallelEmbedder.open(model, workers);
    } catch (RuntimeException e) {
      System.out.println("Embedding model unavailable, nothing to measure: " + e.getMessage());
      return;
    }

    try (embedder) {
      System.out.printf(
          "%s%n  %d labelled examples, %d questions, %d-d embedder, budget %d tokens%n",
          Path.of(source).getFileName(),
          examples.size(),
          questions.size(),
          embedder.dimension(),
          budget);
      if (fixedK > 0) {
        System.out.printf(
            "  FIXED k=%d — every row reads a different amount; this is the comparison E51 warns"
                + " about, not the measurement%n",
            fixedK);
      }

      // Every example is embedded once, and the per-size record vectors are built from the same
      // texts. Re-embedding per size would spend most of the run proving the embedder is
      // deterministic, which E7 already established.
      // Timed and printed as it goes. The first attempt at this sweep ran seventy-five minutes
      // without emitting a row, and the reason was only visible from outside the JVM: load average
      // 128 on six physical cores, because each embedder worker spins up its own native thread
      // pool and those threads spin-wait. The working agreement already records that defect from a
      // bench box.
      // A long run that reports nothing cannot be told from a hung one, so it now reports.
      var exampleVectors =
          timed(
              "examples",
              examples.size(),
              () -> embedder.embedAll(examples.stream().map(Example::text).toList()));
      var queryVectors =
          timed(
              "questions",
              questions.size(),
              () -> embedder.embedAll(questions.stream().map(Question::text).toList()));

      // The globally-nearest ranking, used to resolve "best inside the retrieved records". It is
      // the same similarity the index uses, so a perfect reader is being modelled and not beaten.
      var globalRanking = new ArrayList<int[]>(questions.size());
      for (var vector : queryVectors) {
        globalRanking.add(rankAll(vector, exampleVectors));
      }

      System.out.printf(
          "%n  %14s%10s%8s%16s%11s%11s%n",
          "tokens/record", "records", "k read", "examples seen", "best-in", "majority");
      for (var size : sizes) {
        var records = pack(examples, size);
        var before = embedder instanceof ParallelEmbedder p ? p.truncatedCount() : 0;
        var recordVectors =
            timed(
                "records@" + size,
                records.size(),
                () -> embedder.embedAll(records.stream().map(r -> render(examples, r)).toList()));
        var truncated =
            (embedder instanceof ParallelEmbedder p2 ? p2.truncatedCount() : 0) - before;
        var k = fixedK > 0 ? fixedK : Math.max(1, budget / size);

        var best = 0;
        var majority = 0;
        var seen = 0L;
        for (var q = 0; q < questions.size(); q++) {
          var gold = questions.get(q).gold();
          var top = topK(queryVectors.get(q), recordVectors, k);
          var inside = new HashSet<Integer>();
          for (var record : top) {
            inside.addAll(records.get(record));
          }
          seen += inside.size();

          for (var candidate : globalRanking.get(q)) {
            if (inside.contains(candidate)) {
              if (examples.get(candidate).label().equals(gold)) {
                best++;
              }
              break;
            }
          }

          var votes = new HashMap<String, Integer>();
          for (var index : inside) {
            votes.merge(examples.get(index).label(), 1, Integer::sum);
          }
          var winner =
              votes.entrySet().stream().max(Map.Entry.comparingByValue()).map(Map.Entry::getKey);
          if (winner.isPresent() && winner.get().equals(gold)) {
            majority++;
          }
        }
        var n = questions.size();
        System.out.printf(
            "  %14d%10d%8d%16.0f%11.3f%11.3f%n",
            size, records.size(), k, (double) seen / n, (double) best / n, (double) majority / n);
        // The largest records are the ones that can exceed the embedder's window, and they are
        // also the row the whole sweep is about. A truncated record scores as "large records
        // retrieve badly" when the truth is "the tail of the record was never embedded", which is
        // a different finding with a different fix. Reported per row, loudly, never swallowed.
        if (truncated > 0) {
          System.out.printf(
              "  ^^ %d of %d records at this size were TRUNCATED before embedding — this row"
                  + " measures the embedder's window, not the record size%n",
              truncated, records.size());
        }
      }
    }
  }

  /** One embedding stage, timed, so a slow run is distinguishable from a hung one. */
  private static <T> T timed(String what, int count, java.util.function.Supplier<T> work) {
    var start = System.nanoTime();
    var result = work.get();
    var seconds = (System.nanoTime() - start) / 1_000_000_000.0;
    System.out.printf(
        "  embedded %-14s %6d texts in %6.0fs (%.1f/s)%n", what, count, seconds, count / seconds);
    return result;
  }

  /**
   * Consecutive examples packed until a token target is reached, with a 10% overlap.
   *
   * <p>Deliberately the same shape as the harness's chunker rather than a cleaner one: the point is
   * to measure what our own ingest does, and a better packer would answer a question nobody asked.
   * Tokens are counted as whitespace-separated words, which differs from BPE by a constant factor
   * and moves no comparison, since every row is counted the same way.
   */
  private static List<List<Integer>> pack(List<Example> examples, int tokensPerRecord) {
    var sizes = new int[examples.size()];
    for (var i = 0; i < examples.size(); i++) {
      sizes[i] = examples.get(i).text().split("\\s+").length + 2;
    }
    var records = new ArrayList<List<Integer>>();
    var start = 0;
    while (start < examples.size()) {
      var end = start;
      var total = 0;
      while (end < examples.size() && total + sizes[end] <= tokensPerRecord) {
        total += sizes[end];
        end++;
      }
      end = Math.max(end, start + 1);
      var members = new ArrayList<Integer>(end - start);
      for (var i = start; i < end; i++) {
        members.add(i);
      }
      records.add(members);
      if (end >= examples.size()) {
        break;
      }
      var advance = start;
      var moved = 0;
      var stride = Math.max(1, (int) (tokensPerRecord * 0.9));
      while (advance < end && moved + sizes[advance] <= stride) {
        moved += sizes[advance];
        advance++;
      }
      start = Math.max(advance, start + 1);
    }
    return records;
  }

  private static String render(List<Example> examples, List<Integer> members) {
    return members.stream()
        .map(i -> examples.get(i).text() + "\nlabel: " + examples.get(i).label())
        .collect(Collectors.joining("\n\n"));
  }

  private static int[] topK(float[] query, List<float[]> candidates, int k) {
    var ranking = rankAll(query, candidates);
    return Arrays.copyOf(ranking, Math.min(k, ranking.length));
  }

  private static int[] rankAll(float[] query, List<float[]> candidates) {
    var scored = new double[candidates.size()];
    for (var i = 0; i < candidates.size(); i++) {
      scored[i] = cosine(query, candidates.get(i));
    }
    return java.util.stream.IntStream.range(0, scored.length)
        .boxed()
        .sorted((a, b) -> Double.compare(scored[b], scored[a]))
        .mapToInt(Integer::intValue)
        .toArray();
  }

  private static double cosine(float[] a, float[] b) {
    var dot = 0.0;
    var na = 0.0;
    var nb = 0.0;
    for (var i = 0; i < a.length && i < b.length; i++) {
      dot += (double) a[i] * b[i];
      na += (double) a[i] * a[i];
      nb += (double) b[i] * b[i];
    }
    return na == 0.0 || nb == 0.0 ? 0.0 : dot / (Math.sqrt(na) * Math.sqrt(nb));
  }

  private static List<Example> parseExamples(String json) {
    var out = new ArrayList<Example>();
    for (var object : objectsUnder(json, "\"examples\"")) {
      var text = field(object, "text");
      var label = field(object, "label");
      if (text != null && label != null) {
        out.add(new Example(text, label));
      }
    }
    return out;
  }

  private static List<Question> parseQuestions(String json) {
    var out = new ArrayList<Question>();
    for (var object : objectsUnder(json, "\"questions\"")) {
      var text = field(object, "text");
      var gold = field(object, "gold");
      if (text != null && gold != null) {
        out.add(new Question(text, gold));
      }
    }
    return out;
  }

  /**
   * The objects inside one top-level array, without a JSON dependency.
   *
   * <p>The exported file is written by our own script with a known shape, so a brace-depth scan is
   * enough and adding a parser to the bench module for it would be the larger cost. It is still
   * written to fail visibly rather than silently: the caller prints the count it parsed, and a
   * short count is a short table.
   */
  private static List<String> objectsUnder(String json, String key) {
    var out = new ArrayList<String>();
    var at = json.indexOf(key);
    if (at < 0) {
      return out;
    }
    var open = json.indexOf('[', at);
    if (open < 0) {
      return out;
    }
    var depth = 0;
    var start = -1;
    var inString = false;
    var escaped = false;
    for (var i = open; i < json.length(); i++) {
      var c = json.charAt(i);
      if (escaped) {
        escaped = false;
        continue;
      }
      if (c == '\\') {
        escaped = true;
        continue;
      }
      if (c == '"') {
        inString = !inString;
        continue;
      }
      if (inString) {
        continue;
      }
      if (c == '{') {
        if (depth == 0) {
          start = i;
        }
        depth++;
      } else if (c == '}') {
        depth--;
        if (depth == 0 && start >= 0) {
          out.add(json.substring(start, i + 1));
          start = -1;
        }
      } else if (c == ']' && depth == 0) {
        break;
      }
    }
    return out;
  }

  private static String field(String object, String name) {
    var key = "\"" + name + "\"";
    var at = object.indexOf(key);
    if (at < 0) {
      return null;
    }
    var colon = object.indexOf(':', at + key.length());
    if (colon < 0) {
      return null;
    }
    var quote = object.indexOf('"', colon);
    if (quote < 0) {
      return null;
    }
    var buffer = new StringBuilder();
    var escaped = false;
    for (var i = quote + 1; i < object.length(); i++) {
      var c = object.charAt(i);
      if (escaped) {
        buffer.append(
            switch (c) {
              case 'n' -> '\n';
              case 't' -> '\t';
              case 'r' -> '\r';
              case 'b' -> '\b';
              case 'f' -> '\f';
              case 'u' -> (char) Integer.parseInt(object.substring(i + 1, i + 5), 16);
              default -> c;
            });
        if (c == 'u') {
          i += 4;
        }
        escaped = false;
        continue;
      }
      if (c == '\\') {
        escaped = true;
        continue;
      }
      if (c == '"') {
        break;
      }
      buffer.append(c);
    }
    return buffer.toString();
  }
}
