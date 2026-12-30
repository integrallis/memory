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
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.core.projection.Projection;
import com.integrallis.memory.core.projection.ProjectionPolicy;
import com.integrallis.memory.inference.ModelTokenizer;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/** Published-data evidence availability in actual capped indexes versus matched-k store recall. */
public final class CappedIndexParity {
  private static final int DIMENSION = 768;
  private static final String DATA_SHA =
      "d6f21ea9d60a0d56f34a05b609c79c88a451d2ae03597821ea3d5a9678c3a442";
  private static final String CACHE_SHA =
      "fe8c6cc3357236a7e978629dbd401ff5b0436ec8798299abd000ba6480dd7617";
  private static final String TOKENIZER =
      "org.modeljars.huggingface:ggml-org.qwen3-0.6b-gguf.q4_0:3.0.0-q4_0.1";
  private static final Pattern LINK = Pattern.compile("(?m)^- \\[.*?\\]\\(([^)]+)\\)");

  private CappedIndexParity() {}

  /** Runs one fresh replicate; arguments are a new output directory, dataset and frozen cache. */
  public static void main(String[] args) throws Exception {
    if (args.length != 3)
      throw new IllegalArgumentException("expected output directory, dataset, cache");
    var out = Path.of(args[0]);
    Files.createDirectory(out);
    var data = Path.of(args[1]);
    var cache = Path.of(args[2]);
    if (!hash(data).equals(DATA_SHA) || !hash(cache).equals(CACHE_SHA))
      throw new IllegalStateException("input digest differs from frozen protocol");
    var mapper = new ObjectMapper();
    var settings = RetrievalSettings.defaults();
    var metadata = new LinkedHashMap<String, Object>();
    metadata.put("startedAt", Instant.now().toString());
    metadata.put("datasetSha256", DATA_SHA);
    metadata.put("cacheSha256", CACHE_SHA);
    metadata.put("idScheme", "sha256(questionId+NUL+sessionOrdinal+colon+nativeTurnId)[:32]");
    metadata.put("cacheModel", DatasetSweep.shortNames().get("gemma-300m"));
    metadata.put("tokenizer", TOKENIZER);
    metadata.put("settings", settings.describe());
    metadata.put("java", System.getProperty("java.runtime.version"));
    metadata.put("maxHeapBytes", Runtime.getRuntime().maxMemory());
    mapper.writerWithDefaultPrettyPrinter().writeValue(out.resolve("run.json").toFile(), metadata);
    var queries = queries(data);
    if (queries.size() != 119) throw new IllegalStateException("question population changed");
    if (queries.stream().mapToInt(q -> q.documents().size()).sum() != 58885
        || queries.stream().mapToInt(q -> q.relevant().size()).sum() != 253)
      throw new IllegalStateException("native occurrence population changed");
    var vectors = EmbeddingCache.readRecords(cache);
    if (vectors.size() != 260065) throw new IllegalStateException("cache population changed");
    // Validate the full query population before scoring; never fill a miss after outcomes.
    for (var query : queries) {
      vector(vectors, query.text());
      query.documents().values().forEach(text -> vector(vectors, text));
      if (query.documents().keySet().stream().map(id -> recordId(query.id(), id)).distinct().count()
          != query.documents().size()) throw new IllegalStateException("opaque ID collision");
      if (query.documentTimes().size() != query.documents().size())
        throw new IllegalStateException("incomplete native timestamps");
    }
    var counter = ModelTokenizer.open(TOKENIZER);
    int completed = 0;
    for (var query : queries) {
      var scope = MemoryScope.of("bench", query.id());
      var gold =
          query.relevant().stream()
              .map(id -> recordId(query.id(), id))
              .collect(java.util.stream.Collectors.toCollection(java.util.LinkedHashSet::new));
      try (var store =
          new MemoryStore(
              new InMemoryDocumentStore(),
              new BruteForceVectorIndex(DIMENSION),
              new Bm25TextIndex(),
              settings)) {
        query
            .documents()
            .forEach(
                (id, text) ->
                    store.remember(
                        MemoryRecord.create(
                            recordId(query.id(), id),
                            scope,
                            MemoryType.EPISODIC,
                            text,
                            Map.of("authority", "IMPORT"),
                            query.timeOf(id)),
                        vector(vectors, text)));
        var records = store.records(scope);
        if (records.size() != query.documents().size())
          throw new IllegalStateException("admission changed the corpus");
        var unlimited =
            Projection.renderTree(records, Optional.empty(), ProjectionPolicy.unlimited());
        var baseline = listed(unlimited.get("MEMORY.md"), records);
        if (baseline.size() != records.size())
          throw new IllegalStateException("unlimited index lost records");
        var rows = new ArrayList<Map<String, Object>>();
        var recalls = new HashMap<Integer, List<String>>();
        for (int cap : new int[] {60, 192}) {
          int budget = cap == 60 ? 4000 : 12800;
          for (var selector : ProjectionPolicy.Selector.values()) {
            var policy =
                new ProjectionPolicy(
                    cap,
                    selector,
                    Optional.of(new ProjectionPolicy.TokenBudget(budget, TOKENIZER, counter)));
            var tree = Projection.renderTree(records, Optional.empty(), policy);
            verifyCoverage(tree, records);
            var index = tree.get("MEMORY.md");
            var selected = listed(index, records);
            int k = selected.size();
            if (k == 0) throw new IllegalStateException("no record fits the predeclared budget");
            var recalled =
                recalls.computeIfAbsent(
                    k,
                    count ->
                        store
                            .recall(
                                scope,
                                query.text(),
                                vector(vectors, query.text()),
                                count,
                                MemoryFilter.any(),
                                query.askedAt(),
                                false)
                            .stream()
                            .map(MemoryRecord::id)
                            .toList());
            var prefix = baseline.subList(0, k);
            int tokens = counter.applyAsInt(index);
            if (tokens > budget
                || index.lines().count() > 200
                || index.getBytes(StandardCharsets.UTF_8).length > 25000
                || k > cap) throw new IllegalStateException("render violated its budget");
            var row = new LinkedHashMap<String, Object>();
            row.put("selector", selector.name());
            row.put("cap", cap);
            row.put("budgetTokens", budget);
            row.put("k", k);
            row.put("tokens", tokens);
            row.put("indexSha256", hash(index));
            row.put("indexBytes", index.getBytes(StandardCharsets.UTF_8).length);
            row.put("indexLines", index.lines().count());
            row.put(
                "overflowPages",
                tree.keySet().stream().filter(name -> name.matches("MORE-\\d+\\.md")).count());
            row.put("selected", selected);
            row.put("recalled", recalled);
            row.put("unlimitedPrefix", prefix);
            row.put("selectionScore", score(selected, gold));
            row.put("recallScore", score(recalled, gold));
            row.put("prefixScore", score(prefix, gold));
            rows.add(row);
          }
        }
        var result = new LinkedHashMap<String, Object>();
        result.put("queryId", query.id());
        result.put("askedAt", query.askedAt().toString());
        result.put("records", records.size());
        result.put("gold", gold);
        result.put("nativeGold", query.relevant());
        result.put("unlimitedIds", baseline);
        result.put("arms", rows);
        Files.writeString(
            out.resolve("queries.jsonl"),
            mapper.writeValueAsString(result) + "\n",
            StandardOpenOption.CREATE,
            StandardOpenOption.APPEND);
      }
      System.out.println("completed " + (++completed) + "/" + queries.size());
    }
    metadata.put("completedQueries", completed);
    metadata.put("finishedAt", Instant.now().toString());
    metadata.put("queriesSha256", hash(out.resolve("queries.jsonl")));
    mapper.writerWithDefaultPrettyPrinter().writeValue(out.resolve("run.json").toFile(), metadata);
  }

  record Score(double recall, boolean any, boolean all) {}

  static List<com.integrallis.memory.bench.dataset.EvalSet.Query> queries(Path data)
      throws java.io.IOException {
    var mapper = new ObjectMapper();
    var result = new ArrayList<com.integrallis.memory.bench.dataset.EvalSet.Query>();
    var stamp =
        java.time.format.DateTimeFormatter.ofPattern(
            "yyyy/MM/dd '('EEE')' HH:mm", java.util.Locale.ENGLISH);
    try (var parser = mapper.getFactory().createParser(data.toFile())) {
      if (parser.nextToken() != com.fasterxml.jackson.core.JsonToken.START_ARRAY)
        throw new IllegalArgumentException("expected native question array");
      for (int n = 0;
          n < 125 && parser.nextToken() == com.fasterxml.jackson.core.JsonToken.START_OBJECT;
          n++) {
        com.fasterxml.jackson.databind.JsonNode q = mapper.readTree(parser);
        var sessions = q.required("haystack_sessions");
        var ids = q.required("haystack_session_ids");
        var dates = q.required("haystack_dates");
        if (sessions.size() != ids.size() || ids.size() != dates.size())
          throw new IllegalStateException("incomplete native session metadata");
        var documents = new LinkedHashMap<String, String>();
        var times = new LinkedHashMap<String, Instant>();
        var gold = new java.util.LinkedHashSet<String>();
        for (int s = 0; s < sessions.size(); s++) {
          var at =
              java.time.LocalDateTime.parse(dates.get(s).asText(), stamp)
                  .toInstant(java.time.ZoneOffset.UTC);
          for (int t = 0; t < sessions.get(s).size(); t++) {
            var turn = sessions.get(s).get(t);
            var id = s + ":" + ids.get(s).asText() + "#" + t;
            documents.put(
                id, turn.required("role").asText() + ": " + turn.required("content").asText());
            times.put(id, at);
            if (turn.path("has_answer").asBoolean()) gold.add(id);
          }
        }
        if (!gold.isEmpty())
          result.add(
              new com.integrallis.memory.bench.dataset.EvalSet.Query(
                  q.required("question_id").asText(),
                  q.required("question").asText(),
                  documents,
                  gold,
                  times,
                  java.time.LocalDateTime.parse(q.required("question_date").asText(), stamp)
                      .toInstant(java.time.ZoneOffset.UTC)));
      }
    }
    return List.copyOf(result);
  }

  static String recordId(String queryId, String nativeId) {
    return EmbeddingCache.digest(queryId + "\0" + nativeId);
  }

  static Score score(List<String> ids, Set<String> gold) {
    if (gold.isEmpty() || new HashSet<>(ids).size() != ids.size())
      throw new IllegalArgumentException("unlabelled or duplicate result");
    long hits = ids.stream().filter(gold::contains).count();
    return new Score((double) hits / gold.size(), hits > 0, hits == gold.size());
  }

  static float[] vector(Map<String, float[]> vectors, String text) {
    var value = vectors.get(EmbeddingCache.digest(text));
    if (value == null || value.length != DIMENSION)
      throw new IllegalStateException("missing or wrong-dimensional cached vector");
    for (float part : value)
      if (!Float.isFinite(part)) throw new IllegalStateException("nonfinite cached vector");
    return value;
  }

  static List<String> listed(String markdown, List<MemoryRecord> records) {
    var byPath = new HashMap<String, String>();
    for (var record : records) {
      if (byPath.put(Projection.fileStem(record.id()) + ".md", record.id()) != null)
        throw new IllegalStateException("colliding projected record paths");
    }
    var result = new ArrayList<String>();
    var matcher = LINK.matcher(markdown);
    while (matcher.find()) {
      var path = matcher.group(1);
      var id = byPath.get(path);
      if (id != null) result.add(id);
      else if (!path.matches("MORE-\\d+\\.md") && !path.equals("history/CLOSED.md"))
        throw new IllegalStateException("unknown record link");
    }
    return List.copyOf(result);
  }

  static void verifyCoverage(Map<String, String> tree, List<MemoryRecord> records) {
    var ids = new ArrayList<>(listed(tree.get("MEMORY.md"), records));
    tree.forEach(
        (path, text) -> {
          if (path.matches("MORE-\\d+\\.md")) ids.addAll(listed(text, records));
        });
    if (ids.size() != records.size() || new HashSet<>(ids).size() != records.size())
      throw new IllegalStateException("record listing missing or duplicated");
    for (var record : records)
      if (!tree.containsKey(Projection.fileStem(record.id()) + ".md"))
        throw new IllegalStateException("dangling record link");
  }

  private static String hash(Path path) throws Exception {
    var digest = MessageDigest.getInstance("SHA-256");
    try (var input = Files.newInputStream(path)) {
      var buffer = new byte[65536];
      for (int read; (read = input.read(buffer)) != -1; ) digest.update(buffer, 0, read);
    }
    return HexFormat.of().formatHex(digest.digest());
  }

  private static String hash(String value) throws Exception {
    return HexFormat.of()
        .formatHex(
            MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
  }
}
