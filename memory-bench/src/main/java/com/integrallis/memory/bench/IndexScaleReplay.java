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

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.integrallis.memory.api.admission.AdmissionDecision;
import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.MemoryGovernor;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.api.query.ScoredId;
import com.integrallis.memory.api.store.VectorIndex;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * #210: replays a recorded LongMemEval ingest through the real {@link MemoryStore} admission and
 * hybrid recall twice, once on raw cosine (what #209 makes the {@code vectors} route return) and
 * once with every index score mapped to {@code (1 + cos) / 2} (what the route returned before #209,
 * the map {@code SimilarityFunction.COSINE} applies). Everything else is identical between the
 * arms. Protocol: {@code benchmark-results/2026-11-04-index-scale-impact/README.md}.
 *
 * <p>Writes one JSON line per question: each user turn's admission decision in both arms, the
 * neighbour a near duplicate named, the best raw cosine to the segment at admission, the top-k
 * recall in both arms, and the query's semantic candidate statistics. The harness's id mapping is
 * simulated from these by {@code summarize.py}, which mirrors {@code run_longmemeval.py}.
 *
 * <p>Vectors come only from the embedding cache. A question with any text missing from the cache is
 * reported as not replayed; no model is opened and nothing is embedded.
 */
public final class IndexScaleReplay {

  /** The server's {@code gemma} tier ({@code MemoryServerConfig.GEMMA}). */
  static final String GEMMA =
      "org.modeljars.huggingface:ggml-org.embeddinggemma-300m-gguf.q8_0:3.0.0-q8_0.1";

  static final int DIMENSION = 768;

  /** The harness's {@code retrieve_num} for LongMemEval (lme_protocol.json topk). */
  static final int K = 50;

  /** One fixed "now" for both arms, so recency weighs every arm identically. */
  static final Instant NOW = Instant.parse("2026-11-01T00:00:00Z");

  /** The recorded {@code /config} strings (W1.2 and G12 config-before.json). */
  static final String RECORDED_RETRIEVAL =
      "hybrid floor=0.00 overFetch=4 rrfK=1 recency=w=0.80 diversity=off";

  static final String RECORDED_ADMISSION =
      "exactDedup=true contradictionDetection=true semanticDedup=true@0.9";

  private static final DateTimeFormatter SESSION_DATE =
      DateTimeFormatter.ofPattern("yyyy/MM/dd (EEE) HH:mm", Locale.ENGLISH);

  private IndexScaleReplay() {}

  /** A stored unit: a user turn, as the harness sends it. */
  record Turn(
      int session, int turn, String sessionId, String content, String cacheText, Instant at) {}

  /**
   * The pre-#209 score scale over an exact index: every hit's score becomes {@code (1 + s) / 2}.
   * Ranking is unchanged because the map is monotone; only thresholds see the difference.
   */
  static final class HalfShiftedIndex implements VectorIndex {
    private final VectorIndex delegate;

    HalfShiftedIndex(VectorIndex delegate) {
      this.delegate = delegate;
    }

    @Override
    public int dimension() {
      return delegate.dimension();
    }

    @Override
    public void upsert(MemoryRecord record, float[] vector) {
      delegate.upsert(record, vector);
    }

    @Override
    public boolean upsertRecord(MemoryRecord record) {
      return delegate.upsertRecord(record);
    }

    @Override
    public boolean delete(com.integrallis.memory.api.model.MemoryScope segment, String id) {
      return delegate.delete(segment, id);
    }

    @Override
    public boolean contains(com.integrallis.memory.api.model.MemoryScope segment, String id) {
      return delegate.contains(segment, id);
    }

    @Override
    public Optional<float[]> vectorOf(
        com.integrallis.memory.api.model.MemoryScope segment, String id) {
      return delegate.vectorOf(segment, id);
    }

    @Override
    public boolean needsRefresh(MemoryRecord record) {
      return delegate.needsRefresh(record);
    }

    @Override
    public boolean needsReembedding(MemoryRecord record) {
      return delegate.needsReembedding(record);
    }

    @Override
    public int size() {
      return delegate.size();
    }

    @Override
    public List<ScoredId> search(float[] query, int k, MemoryFilter filter) {
      return delegate.search(query, k, filter).stream()
          .map(hit -> new ScoredId(hit.id(), (1f + hit.score()) / 2f))
          .toList();
    }

    @Override
    public com.integrallis.memory.api.store.CommitResult commit() {
      return delegate.commit();
    }

    @Override
    public void clear() {
      delegate.clear();
    }

    @Override
    public void compact() {
      delegate.compact();
    }

    @Override
    public void close() {
      delegate.close();
    }
  }

  /**
   * Arguments: the output JSONL, the directory holding (or receiving) the merged cache, then {@code
   * name=path} for each dataset, then {@code --sources} and the cache files to merge.
   */
  public static void main(String[] args) throws IOException {
    if (args.length < 5) {
      throw new IllegalArgumentException(
          "usage: IndexScaleReplay <out.jsonl> <cacheDir> <name=dataset.json>... --sources"
              + " <cache.vec>...");
    }
    var out = Path.of(args[0]);
    var cacheDir = Path.of(args[1]);
    var datasets = new LinkedHashMap<String, Path>();
    var sources = new ArrayList<Path>();
    var inSources = false;
    for (var i = 2; i < args.length; i++) {
      if (args[i].equals("--sources")) {
        inSources = true;
      } else if (inSources) {
        sources.add(Path.of(args[i]));
      } else {
        var cut = args[i].indexOf('=');
        datasets.put(args[i].substring(0, cut), Path.of(args[i].substring(cut + 1)));
      }
    }

    // The recorded runs had recency on at 0.80, the default until #842; pinned to replay them.
    var retrieval = RetrievalSettings.defaults().hybrid().withRecency(0.8);
    var admission = AdmissionSettings.defaults();
    requireEqual("retrieval", RECORDED_RETRIEVAL, retrieval.describe());
    requireEqual("admission", RECORDED_ADMISSION, admission.describe());

    var cache = openCache(cacheDir, sources);
    Files.createDirectories(out.toAbsolutePath().getParent());
    var mapper = new ObjectMapper();
    try (var writer = Files.newBufferedWriter(out, StandardCharsets.UTF_8)) {
      for (var dataset : datasets.entrySet()) {
        replayDataset(
            dataset.getKey(), dataset.getValue(), cache, retrieval, admission, mapper, writer);
      }
    }
  }

  private static void requireEqual(String what, String recorded, String built) {
    if (!recorded.equals(built)) {
      throw new IllegalStateException(
          what + " settings differ from the recorded /config: " + built + " vs " + recorded);
    }
    System.out.println("[replay] " + what + ": " + built + " (matches the recorded /config)");
  }

  /** Merges the sources into one cache under the name the cache reader looks for, once. */
  private static EmbeddingCache openCache(Path cacheDir, List<Path> sources) {
    var target = EmbeddingCache.fileFor(cacheDir.toAbsolutePath(), GEMMA, DIMENSION);
    if (!Files.exists(target)) {
      try {
        Files.createDirectories(cacheDir);
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
      var report = EmbeddingCache.merge(sources, target);
      System.out.printf(
          "[replay] merged %d records (%d distinct, %d agreeing duplicates) into %s%n",
          report.read(), report.written(), report.duplicates(), target);
    }
    System.setProperty("memory.bench.embeddingCache", cacheDir.toAbsolutePath().toString());
    var cache = EmbeddingCache.open(GEMMA, DIMENSION);
    System.out.printf(
        "[replay] cache %s holds %d vectors%n", DisplayPaths.of(target), cache.loadedCount());
    return cache;
  }

  /** An embedder that refuses: the replay reads vectors from the cache and never embeds. */
  private static final Embedder REFUSE =
      text -> {
        throw new IllegalStateException("not in the cache; the replay never embeds: " + text);
      };

  private static void replayDataset(
      String name,
      Path file,
      EmbeddingCache cache,
      RetrievalSettings retrieval,
      AdmissionSettings admission,
      ObjectMapper mapper,
      BufferedWriter writer)
      throws IOException {
    var replayed = 0;
    var skipped = 0;
    try (var parser = new JsonFactory(mapper).createParser(Files.newInputStream(file))) {
      if (parser.nextToken() != JsonToken.START_ARRAY) {
        throw new IllegalStateException("expected a JSON array at the root of " + file);
      }
      var index = -1;
      while (parser.nextToken() == JsonToken.START_OBJECT) {
        JsonNode entry = mapper.readTree(parser);
        index++;
        var turns = turnsOf(entry);
        var question = entry.path("question").asText();
        var texts = new ArrayList<String>(turns.size() + 1);
        turns.forEach(turn -> texts.add(turn.cacheText()));
        texts.add(question);
        var distinct = new java.util.HashSet<>(texts).size();
        var line = new LinkedHashMap<String, Object>();
        line.put("dataset", name);
        line.put("index", index);
        line.put("question_id", entry.path("question_id").asText());
        line.put("turns", turns.size());
        if (turns.isEmpty() || cache.cachedCount(texts) != distinct) {
          line.put("replayed", false);
          line.put("cached", cache.cachedCount(texts));
          line.put("distinct_texts", distinct);
          skipped++;
        } else {
          var vectors = cache.embedAll(texts, REFUSE);
          var query = vectors.getLast();
          var bug = replayArm(entry, turns, vectors, query, true, retrieval, admission);
          var fix = replayArm(entry, turns, vectors, query, false, retrieval, admission);
          line.put("replayed", true);
          line.put("bug", bug);
          line.put("fix", fix);
          replayed++;
        }
        writer.write(mapper.writeValueAsString(line));
        writer.newLine();
      }
    }
    System.out.printf(
        "[replay] %s: %d questions replayed, %d not replayed (texts missing from the cache)%n",
        name, replayed, skipped);
  }

  /** User turns only, stripped and non-empty, in the harness's submission order. */
  static List<Turn> turnsOf(JsonNode entry) {
    var sessionIds = entry.path("haystack_session_ids");
    var dates = entry.path("haystack_dates");
    var sessions = entry.path("haystack_sessions");
    var turns = new ArrayList<Turn>();
    for (var s = 0; s < sessions.size(); s++) {
      var date = parse(dates.path(s).asText());
      var session = sessions.path(s);
      for (var t = 0; t < session.size(); t++) {
        var turn = session.path(t);
        if (!turn.path("role").asText().equals("user")) {
          continue;
        }
        var raw = turn.path("content").asText();
        var content = raw.strip();
        if (content.isEmpty()) {
          continue;
        }
        var second = Math.min(59, t);
        turns.add(
            new Turn(
                s,
                t,
                sessionIds.path(s).asText(),
                content,
                // The only cached form of the turn (LongMemEvalEvalSet.java:135): a proxy for the
                // bare text the harness stored, validated against the recorded runs.
                "user: " + raw,
                date.map(d -> d.plusSeconds(second)).orElse(NOW)));
      }
    }
    return turns;
  }

  private static Optional<Instant> parse(String text) {
    try {
      return Optional.of(LocalDateTime.parse(text, SESSION_DATE).toInstant(ZoneOffset.UTC));
    } catch (DateTimeParseException e) {
      return Optional.empty();
    }
  }

  private static Map<String, Object> replayArm(
      JsonNode entry,
      List<Turn> turns,
      List<float[]> vectors,
      float[] query,
      boolean halfShifted,
      RetrievalSettings retrieval,
      AdmissionSettings admission) {
    var exact = new BruteForceVectorIndex(DIMENSION);
    VectorIndex index = halfShifted ? new HalfShiftedIndex(exact) : exact;
    var scope = MemoryScope.of("longmemeval", "replay-" + entry.path("question_id").asText());
    var segment = MemoryFilter.any().inScope(scope.segment());
    var decisions = new ArrayList<Map<String, Object>>(turns.size());
    var arm = new LinkedHashMap<String, Object>();
    try (var store =
        new MemoryStore(
            new InMemoryDocumentStore(), index, new Bm25TextIndex(), retrieval, null, 3)) {
      for (var i = 0; i < turns.size(); i++) {
        var turn = turns.get(i);
        var vector = vectors.get(i);
        // The best raw cosine to anything already in the segment, read from the exact index
        // before admission; reported, never used to decide.
        var best = exact.search(vector, 1, segment);
        var metadata = new LinkedHashMap<String, String>();
        metadata.put("authority", "IMPORT");
        metadata.put("trust", "REPORTED");
        metadata.put("topics", "longmemeval");
        metadata.put("sessionId", turn.sessionId());
        var record =
            MemoryRecord.create(
                "t" + turn.session() + "-" + turn.turn(),
                scope,
                MemoryType.SEMANTIC,
                turn.content(),
                metadata,
                turn.at());
        var decision =
            store.admit(
                record,
                vector,
                admission,
                MemoryGovernor.none(),
                NOW,
                com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                    "benchmark: writes the engine directly"));
        var row = new LinkedHashMap<String, Object>();
        row.put("id", record.id());
        row.put("best", best.isEmpty() ? null : best.getFirst().score());
        switch (decision) {
          case AdmissionDecision.Admitted admitted -> row.put("kind", "admitted");
          case AdmissionDecision.ExactDuplicate duplicate -> {
            row.put("kind", "exact");
            row.put("existing", duplicate.existingId());
          }
          case AdmissionDecision.NearDuplicate near -> {
            row.put("kind", "near");
            row.put("existing", near.existingId());
            row.put("similarity", near.similarity());
          }
          default -> row.put("kind", decision.getClass().getSimpleName());
        }
        decisions.add(row);
      }
      var hits =
          store.recall(
              scope, entry.path("question").asText(), query, K, MemoryFilter.any(), NOW, false);
      arm.put("hits", hits.stream().map(MemoryRecord::id).toList());
      var candidates = K * retrieval.overFetch();
      var semantic = exact.search(query, candidates, segment);
      arm.put("segment", exact.size());
      arm.put("semantic_fetched", semantic.size());
      arm.put("semantic_nonpositive", semantic.stream().filter(hit -> hit.score() <= 0f).count());
      arm.put(
          "semantic_kept",
          index.search(query, candidates, segment).stream()
              .filter(hit -> hit.score() > retrieval.similarityFloor())
              .count());
    }
    arm.put("decisions", decisions);
    return arm;
  }
}
