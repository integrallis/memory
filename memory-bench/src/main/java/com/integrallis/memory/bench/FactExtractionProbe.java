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
import com.integrallis.memory.api.inference.FactExtractor;
import com.integrallis.memory.api.inference.PredicateResolver;
import com.integrallis.memory.api.inference.PredicateVocabulary;
import com.integrallis.memory.inference.LocalChatModel;
import com.integrallis.memory.server.extraction.LocalFactExtractor;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * #134 S1: how faithfully a local model extracts facts, scored without a reader.
 *
 * <p>FactConsolidation contexts are numbered fact sentences, so every chunk carries its own ground
 * truth. A sentence is <em>covered</em> when some extracted fact's subject and object both appear
 * in it; an extracted fact is <em>supported</em> when one sentence contains both. Recall is covered
 * over scoreable sentences (whole lines only: the chunker cuts lines at chunk edges, and a cut line
 * is never scored); precision is supported over extracted. Each model runs the production {@link
 * LocalFactExtractor}: the server's instruction, parser and predicate resolver.
 *
 * <p>Arguments: the chunk dump ({@code harness/dump_cr_chunks.py}), the output directory, the
 * output token cap, then one or more {@code modeljars:<coordinate>} model ids.
 */
public final class FactExtractionProbe {

  private static final Pattern FACT_LINE = Pattern.compile("^\\d+\\. (.+)$");

  private FactExtractionProbe() {}

  public static void main(String[] args) throws IOException {
    var dump = Path.of(args[0]);
    var out = Path.of(args[1]);
    var maxTokens = Integer.parseInt(args[2]);
    Files.createDirectories(out);
    var mapper = new ObjectMapper();
    var root = mapper.readTree(dump.toFile());
    var chunks = new ArrayList<String>();
    for (var context : root.path("contexts")) {
      for (var chunk : context.path("chunks")) {
        chunks.add(chunk.asText());
      }
    }
    // A smoke run limits the chunks; a measured run never sets this, and the summary records it.
    var limit = System.getenv().getOrDefault("PROBE_LIMIT", "");
    if (!limit.isBlank()) {
      chunks.subList(Math.min(Integer.parseInt(limit), chunks.size()), chunks.size()).clear();
    }
    var resolver = PredicateResolver.of(true, PredicateVocabulary.discover());
    for (var i = 3; i < args.length; i++) {
      probe(args[i], chunks, resolver, maxTokens, out, mapper, dump);
    }
  }

  private static void probe(
      String modelId,
      List<String> chunks,
      PredicateResolver resolver,
      int maxTokens,
      Path out,
      ObjectMapper mapper,
      Path dump)
      throws IOException {
    var name =
        modelId.replaceAll("[^A-Za-z0-9._-]+", "_") + System.getenv().getOrDefault("PROBE_TAG", "");
    var raw = out.resolve(name + ".jsonl");
    var loadStart = System.nanoTime();
    var batch = Integer.parseInt(System.getenv().getOrDefault("PROBE_BATCH", "1"));
    var workers = Integer.parseInt(System.getenv().getOrDefault("PROBE_WORKERS", "1"));
    var batchSize = Integer.parseInt(System.getenv().getOrDefault("PROBE_BATCH_SIZE", "8"));
    var batchMode = Boolean.parseBoolean(System.getenv().getOrDefault("PROBE_BATCH_MODE", "false"));
    // The model's per-load context bound (models#357, #392); 0, the default, sets none of its own.
    var maxContext = Integer.parseInt(System.getenv().getOrDefault("PROBE_MAX_CONTEXT", "0"));
    // Local only, through the bench's one resolver (#255): a bare hosted id or openai: is refused.
    var local = BenchModels.localOnly(BenchModels.resolve("model argument", modelId, Map.of()));
    try (var model = LocalChatModel.open(local.configured(), batch, maxContext);
        var extractor = new LocalFactExtractor(model, resolver, maxTokens);
        var writer = Files.newBufferedWriter(raw, StandardCharsets.UTF_8)) {
      var loadMs = (System.nanoTime() - loadStart) / 1_000_000;
      var scoreable = 0;
      var covered = 0;
      var extracted = 0;
      var supported = 0;
      var totalMs = 0L;
      var chunkErrors = 0;
      // Extraction runs on `workers` threads, as ingestion does; scoring is sequential and cheap.
      var results = new java.util.concurrent.ConcurrentHashMap<Integer, Object[]>();
      var wallStart = System.nanoTime();
      if (batchMode) {
        // Shared-prefix batch extraction: group chunks into batches of `batchSize` and
        // call extractBatch once per batch. The model's scheduler handles shared-prefix
        // optimization internally when batch > 1 (#32).
        for (var b = 0; b < chunks.size(); b += batchSize) {
          var end = Math.min(b + batchSize, chunks.size());
          var batchTexts = chunks.subList(b, end);
          var batchStart = System.nanoTime();
          try {
            var factsList = extractor.extractBatch(batchTexts, List.of());
            var batchMs = (System.nanoTime() - batchStart) / 1_000_000;
            for (var i = 0; i < factsList.size(); i++) {
              results.put(
                  b + i,
                  new Object[] {
                    factsList.get(i),
                    batchMs / factsList.size(),
                    model.lastUsage().orElse(null),
                    null
                  });
            }
          } catch (RuntimeException | Error e) {
            var batchMs = (System.nanoTime() - batchStart) / 1_000_000;
            for (var i = 0; i < batchTexts.size(); i++) {
              results.put(
                  b + i,
                  new Object[] {
                    List.<FactExtractor.Fact>of(), batchMs / batchTexts.size(), null, e
                  });
            }
          }
        }
      } else {
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(workers)) {
          for (var c = 0; c < chunks.size(); c++) {
            var index = c;
            pool.submit(
                () -> {
                  var start = System.nanoTime();
                  try {
                    var facts = extractor.extract(chunks.get(index));
                    var ms = (System.nanoTime() - start) / 1_000_000;
                    results.put(
                        index, new Object[] {facts, ms, model.lastUsage().orElse(null), null});
                  } catch (RuntimeException | Error e) {
                    // A submitted task's exception is held in a Future nobody reads: record it per
                    // chunk, or the run fails later on a missing result and the cause is lost.
                    var ms = (System.nanoTime() - start) / 1_000_000;
                    results.put(index, new Object[] {List.<FactExtractor.Fact>of(), ms, null, e});
                  }
                });
          }
        }
      }
      var wallMs = (System.nanoTime() - wallStart) / 1_000_000;
      for (var c = 0; c < chunks.size(); c++) {
        var sentences = sentences(chunks.get(c));
        var result = results.get(c);
        @SuppressWarnings("unchecked")
        var facts = (List<FactExtractor.Fact>) result[0];
        var ms = (long) result[1];
        var usage = (LocalChatModel.Usage) result[2];
        var failure = (Throwable) result[3];
        if (failure != null) {
          chunkErrors++;
        }
        totalMs += ms;
        var chunkCovered = 0;
        for (var sentence : sentences) {
          var s = norm(sentence);
          if (facts.stream().anyMatch(f -> mentions(s, f))) {
            chunkCovered++;
          }
        }
        var chunkSupported = 0;
        for (var fact : facts) {
          if (sentences.stream().anyMatch(sentence -> mentions(norm(sentence), fact))) {
            chunkSupported++;
          }
        }
        scoreable += sentences.size();
        covered += chunkCovered;
        extracted += facts.size();
        supported += chunkSupported;
        var line = new LinkedHashMap<String, Object>();
        line.put("chunk", c);
        line.put("ms", ms);
        line.put("sentences", sentences.size());
        line.put("covered", chunkCovered);
        line.put("facts", facts.size());
        line.put("supported", chunkSupported);
        if (failure != null) {
          line.put("error", failure.toString());
        }
        if (usage != null && workers == 1) {
          // With several workers the last usage may belong to another chunk, so it is recorded
          // only when calls are sequential.
          line.put("promptTokens", usage.promptTokens());
          line.put("completionTokens", usage.completionTokens());
          line.put("prefillMs", usage.prefillMs());
          line.put("decodeMs", usage.decodeMs());
          line.put("decodeTokensPerSecond", usage.decodeTokensPerSecond());
        }
        var listed = new ArrayList<Map<String, Object>>();
        for (var f : facts) {
          listed.add(
              Map.of(
                  "subject", f.subject(),
                  "predicate", f.predicate(),
                  "object", f.object(),
                  "singleValued", f.singleValued()));
        }
        line.put("extracted", listed);
        writer.write(mapper.writeValueAsString(line));
        writer.newLine();
        writer.flush();
        System.out.printf(
            "%s chunk %d/%d: %d/%d covered, %d/%d supported, %d ms%n",
            name,
            c + 1,
            chunks.size(),
            chunkCovered,
            sentences.size(),
            chunkSupported,
            facts.size(),
            ms);
      }
      var summary = new LinkedHashMap<String, Object>();
      summary.put("model", modelId);
      summary.put("chunks", chunks.size());
      summary.put("maxOutputTokens", maxTokens);
      summary.put("maxContextLength", model.maxContextLength());
      summary.put("contextCapacity", model.contextCapacity());
      summary.put("scoreableSentences", scoreable);
      summary.put("covered", covered);
      summary.put("recall", scoreable == 0 ? 0.0 : (double) covered / scoreable);
      summary.put("extracted", extracted);
      summary.put("supported", supported);
      summary.put("precision", extracted == 0 ? 0.0 : (double) supported / extracted);
      summary.put("callFailures", extractor.callFailures());
      summary.put("chunkErrors", chunkErrors);
      summary.put("strippedThinking", model.strippedThinking());
      summary.put("loadMs", loadMs);
      summary.put("extractMsTotal", totalMs);
      summary.put("wallMs", wallMs);
      summary.put("workers", workers);
      summary.put("batch", batch);
      summary.put("batchSize", batchSize);
      summary.put("batchMode", batchMode);
      summary.put("chunksPerHour", wallMs == 0 ? 0.0 : chunks.size() * 3_600_000.0 / wallMs);
      summary.put("dump", dump.getFileName().toString());
      summary.put("javaVersion", System.getProperty("java.version"));
      summary.put("cpus", Runtime.getRuntime().availableProcessors());
      summary.put("finishedAt", Instant.now().toString());
      Files.writeString(
          out.resolve(name + ".summary.json"),
          mapper.writerWithDefaultPrettyPrinter().writeValueAsString(summary) + "\n");
      System.out.println("SUMMARY " + mapper.writeValueAsString(summary));
    } catch (Exception e) {
      Files.writeString(out.resolve(name + ".error.txt"), e + "\n", StandardCharsets.UTF_8);
      System.out.println("FAILED " + modelId + ": " + e);
    }
  }

  /**
   * Whole numbered fact lines; the first and last line of a chunk may be cut and are not scored.
   */
  static List<String> sentences(String chunk) {
    var lines = chunk.split("\n", -1);
    var out = new ArrayList<String>();
    for (var i = 0; i < lines.length; i++) {
      var cutAtStart = i == 0 && !chunk.startsWith("Here is a list of facts");
      var cutAtEnd = i == lines.length - 1 && !chunk.endsWith("\n");
      var m = FACT_LINE.matcher(lines[i]);
      if (!cutAtStart && !cutAtEnd && m.matches()) {
        out.add(m.group(1));
      }
    }
    return out;
  }

  private static boolean mentions(String normalisedSentence, FactExtractor.Fact fact) {
    var subject = norm(fact.subject());
    var object = norm(fact.object());
    return !subject.isEmpty()
        && !object.isEmpty()
        && normalisedSentence.contains(subject)
        && normalisedSentence.contains(object);
  }

  /** Lower case, hyphens and underscores as spaces, punctuation dropped, whitespace collapsed. */
  static String norm(String text) {
    return text.toLowerCase(Locale.ROOT)
        .replace('-', ' ')
        .replace('_', ' ')
        .replaceAll("[^\\p{L}\\p{N} ]+", " ")
        .replaceAll("\\s+", " ")
        .strip();
  }
}
