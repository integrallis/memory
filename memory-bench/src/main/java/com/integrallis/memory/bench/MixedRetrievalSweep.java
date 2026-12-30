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
import com.integrallis.memory.bench.dataset.DatasetSource;
import com.integrallis.memory.bench.dataset.EvalSet;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/** Family-B oracle partition experiment (#288), using frozen embeddings and the real store. */
public final class MixedRetrievalSweep {
  static final MemoryScope SCOPE = MemoryScope.of("qualification", "mixed-source");
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final List<String> SOURCES = List.of("hotpotqa", "musique", "2wikimultihop");
  private static final List<String> CHANNELS = List.of("hybrid", "semantic", "lexical");
  private static final String MODEL =
      "org.modeljars.huggingface:ggml-org.embeddinggemma-300m-gguf.q8_0:3.0.0-q8_0.1";
  private static final int DIMENSION = 768;
  private static final int LIMIT = 200;
  private static final int K = 5;

  private MixedRetrievalSweep() {}

  record Question(String source, String id, String text, Set<String> gold) {}

  record Corpus(
      Map<String, String> documents,
      Map<String, Set<String>> sourceIds,
      List<Question> questions,
      int inputDocuments) {}

  record Observation(
      String source, String id, String channel, String arm, int seed, List<String> returned) {}

  /**
   * Runs the frozen G/O comparison; evidence is created exclusively and partial runs are retained.
   *
   * @param args existing cache, new JSONL output, protocol file
   * @throws IOException if an input or output cannot be read or written
   */
  public static void main(String[] args) throws IOException {
    if (args.length != 3) throw new IllegalArgumentException("expected cache, output, protocol");
    var commit = System.getProperty("partition.commit", "");
    if (!commit.matches("[0-9a-f]{40}"))
      throw new IllegalArgumentException("source commit required");
    var root = Path.of("").toAbsolutePath().normalize();
    var cacheFile = Path.of(args[0]);
    var output = Path.of(args[1]);
    var protocol = Path.of(args[2]);
    if (Files.exists(output)) throw new IllegalArgumentException("refusing to overwrite output");
    var input = new TreeMap<String, List<EvalSet.Query>>();
    var sources = new TreeMap<String, Object>();
    for (var name : SOURCES) {
      var source = DatasetSource.named(name);
      var file = source.resolve();
      var eval = DatasetSweep.load(name, file, LIMIT);
      input.put(name, eval.queries());
      sources.put(name, Map.of("sha256", sha(file), "provenance", eval.provenance()));
    }
    var corpus = prepare(input, LIMIT);
    var cacheBefore = sha(cacheFile);
    var vectors = EmbeddingCache.readRecords(cacheFile);
    validateVectors(corpus, vectors, DIMENSION);
    Files.createDirectories(output.toAbsolutePath().getParent());
    try (var writer =
        Files.newBufferedWriter(output, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW)) {
      var metadata = new LinkedHashMap<String, Object>();
      metadata.put("kind", "start");
      metadata.put("sourceCommit", commit);
      metadata.put("startedUtc", Instant.now().toString());
      metadata.put("datasets", sources);
      metadata.put("cacheSha256", cacheBefore);
      metadata.put("cacheRecords", vectors.size());
      metadata.put("model", MODEL);
      metadata.put("dimension", DIMENSION);
      metadata.put("prefixes", "none");
      metadata.put("protocolSha256", sha(protocol));
      metadata.put("java", System.getProperty("java.runtime.version"));
      metadata.put("os", System.getProperty("os.name") + " " + System.getProperty("os.version"));
      metadata.put("arch", System.getProperty("os.arch"));
      metadata.put("processors", Runtime.getRuntime().availableProcessors());
      metadata.put("maxHeapBytes", Runtime.getRuntime().maxMemory());
      metadata.put("runtimeArtifacts", runtimeArtifacts(root));
      metadata.put("k", K);
      metadata.put("questionsPerSource", LIMIT);
      metadata.put("seeds", List.of(1, 2, 3));
      metadata.put("inputDocuments", corpus.inputDocuments());
      metadata.put("documentIds", new TreeSet<>(corpus.documents().keySet()));
      metadata.put("sourceIds", corpus.sourceIds());
      metadata.put("timestamp", EvalSet.TIMELESS.toString());
      metadata.put("touch", false);
      metadata.put("reranker", "off");
      metadata.put("recencyLookahead", MemoryStore.RECENCY_LOOKAHEAD);
      var settings = new TreeMap<String, Object>();
      for (var channel : CHANNELS) settings.put(channel, settings(channel));
      metadata.put("settings", settings);
      line(writer, metadata);
      for (var q : corpus.questions()) {
        line(
            writer,
            Map.of(
                "kind",
                "question",
                "source",
                q.source(),
                "id",
                q.id(),
                "textSha256",
                sha(q.text()),
                "gold",
                q.gold()));
      }
      var count = 0;
      for (var seed : List.of(1, 2, 3)) {
        for (var channel : CHANNELS) {
          for (var observation : evaluate(corpus, vectors, DIMENSION, channel, seed)) {
            var row = new LinkedHashMap<String, Object>();
            row.put("kind", "observation");
            row.put("source", observation.source());
            row.put("id", observation.id());
            row.put("channel", observation.channel());
            row.put("arm", observation.arm());
            row.put("seed", observation.seed());
            row.put("returned", observation.returned());
            line(writer, row);
            count++;
          }
          writer.flush();
          System.out.printf(
              "Completed seed %d channel %s; %d observations%n", seed, channel, count);
        }
      }
      if (!cacheBefore.equals(sha(cacheFile)))
        throw new IllegalStateException("cache changed during run");
      if (count != 10800) throw new IllegalStateException("incomplete observation count");
      line(
          writer,
          Map.of(
              "kind",
              "complete",
              "observations",
              count,
              "cacheSha256",
              cacheBefore,
              "finishedUtc",
              Instant.now().toString()));
    }
  }

  static Corpus prepare(Map<String, List<EvalSet.Query>> input, int expectedPerSource) {
    if (input.isEmpty() || expectedPerSource < 1)
      throw new IllegalArgumentException("empty experiment");
    var documents = new TreeMap<String, String>();
    var sources = new TreeMap<String, Set<String>>();
    var questions = new ArrayList<Question>();
    var inputDocuments = 0;
    for (var entry : new TreeMap<>(input).entrySet()) {
      if (entry.getKey().isBlank() || entry.getValue().size() != expectedPerSource)
        throw new IllegalArgumentException("missing source or question count");
      var seen = new HashSet<String>();
      var ids = new TreeSet<String>();
      for (var query : entry.getValue()) {
        if (query.id().isBlank()
            || query.text().isBlank()
            || !seen.add(query.id())
            || query.relevant().isEmpty())
          throw new IllegalArgumentException("invalid or duplicate question");
        var gold = new TreeSet<String>();
        for (var doc : query.documents().entrySet()) {
          if (doc.getValue().isBlank()) throw new IllegalArgumentException("empty document");
          var id = sha(doc.getValue());
          var previous = documents.putIfAbsent(id, doc.getValue());
          if (previous != null && !previous.equals(doc.getValue()))
            throw new IllegalStateException("document identity conflict");
          ids.add(id);
          if (query.relevant().contains(doc.getKey())) gold.add(id);
          inputDocuments++;
        }
        if (gold.isEmpty()) throw new IllegalArgumentException("no mapped gold paragraphs");
        questions.add(
            new Question(
                entry.getKey(), query.id(), query.text(), Collections.unmodifiableSet(gold)));
      }
      sources.put(entry.getKey(), Collections.unmodifiableSet(ids));
    }
    return new Corpus(
        Collections.unmodifiableMap(documents),
        Collections.unmodifiableMap(sources),
        List.copyOf(questions),
        inputDocuments);
  }

  static void validateVectors(Corpus corpus, Map<String, float[]> vectors, int dimension) {
    var texts = new ArrayList<>(corpus.documents().values());
    corpus.questions().forEach(q -> texts.add(q.text()));
    for (var text : texts) {
      var key = EmbeddingCache.digest(text);
      var vector = vectors.get(key);
      if (vector == null || vector.length != dimension)
        throw new IllegalArgumentException("missing or incompatible cached vector: " + key);
      for (var value : vector) {
        if (!Float.isFinite(value)) throw new IllegalArgumentException("nonfinite vector: " + key);
      }
    }
  }

  static List<Observation> evaluate(
      Corpus corpus, Map<String, float[]> vectors, int dimension, String channel, int seed) {
    validateVectors(corpus, vectors, dimension);
    var order = new ArrayList<>(corpus.documents().keySet());
    Collections.shuffle(order, new Random(seed));
    var observations = new ArrayList<Observation>();
    try (var global = build(corpus, order, vectors, dimension, channel)) {
      for (var q : corpus.questions()) {
        observations.add(
            new Observation(
                q.source(),
                q.id(),
                channel,
                "G",
                seed,
                recall(global, q, vectors.get(EmbeddingCache.digest(q.text())))));
      }
    }
    for (var source : corpus.sourceIds().entrySet()) {
      var localOrder = order.stream().filter(source.getValue()::contains).toList();
      try (var local = build(corpus, localOrder, vectors, dimension, channel)) {
        for (var q : corpus.questions()) {
          if (q.source().equals(source.getKey())) {
            observations.add(
                new Observation(
                    q.source(),
                    q.id(),
                    channel,
                    "O",
                    seed,
                    recall(local, q, vectors.get(EmbeddingCache.digest(q.text())))));
          }
        }
      }
    }
    return List.copyOf(observations);
  }

  private static MemoryStore build(
      Corpus corpus,
      List<String> ids,
      Map<String, float[]> vectors,
      int dimension,
      String channel) {
    var store =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(dimension),
            new Bm25TextIndex(),
            settings(channel));
    try {
      for (var id : ids) {
        var text = corpus.documents().get(id);
        store.remember(
            MemoryRecord.create(id, SCOPE, MemoryType.SEMANTIC, text, Map.of(), EvalSet.TIMELESS),
            vectors.get(EmbeddingCache.digest(text)));
      }
      return store;
    } catch (RuntimeException | Error failure) {
      store.close();
      throw failure;
    }
  }

  static List<String> recall(MemoryStore store, Question question, float[] vector) {
    return store
        .recall(SCOPE, question.text(), vector, K, MemoryFilter.any(), EvalSet.TIMELESS, false)
        .stream()
        .map(MemoryRecord::id)
        .toList();
  }

  private static RetrievalSettings settings(String channel) {
    return switch (channel) {
      case "hybrid" -> RetrievalSettings.defaults().hybrid();
      case "semantic" -> RetrievalSettings.defaults().semanticOnly();
      case "lexical" -> RetrievalSettings.defaults().lexicalOnly();
      default -> throw new IllegalArgumentException("unknown channel");
    };
  }

  private static Map<String, String> runtimeArtifacts(Path root) throws IOException {
    var artifacts = new TreeMap<String, String>();
    for (var entry : System.getProperty("java.class.path").split(java.io.File.pathSeparator)) {
      var path = Path.of(entry).toAbsolutePath().normalize();
      if (!Files.exists(path)) continue;
      if (Files.isDirectory(path)) {
        if (!path.startsWith(root))
          throw new IllegalStateException("runtime directory outside checkout");
        try (var files = Files.walk(path)) {
          for (var file : files.filter(Files::isRegularFile).sorted().toList()) {
            artifacts.put(root.relativize(file).toString().replace('\\', '/'), sha(file));
          }
        }
      } else {
        var key = "jars/" + path.getFileName();
        var digest = sha(path);
        var previous = artifacts.putIfAbsent(key, digest);
        if (previous != null && !previous.equals(digest))
          throw new IllegalStateException("runtime name conflict");
      }
    }
    return artifacts;
  }

  private static void line(BufferedWriter writer, Object value) throws IOException {
    writer.write(JSON.writeValueAsString(value));
    writer.newLine();
  }

  private static String sha(String text) {
    return HexFormat.of().formatHex(digest().digest(text.getBytes(StandardCharsets.UTF_8)));
  }

  private static String sha(Path file) throws IOException {
    var digest = digest();
    try (var stream = Files.newInputStream(file)) {
      var buffer = new byte[65536];
      for (int n; (n = stream.read(buffer)) != -1; ) digest.update(buffer, 0, n);
    }
    return HexFormat.of().formatHex(digest.digest());
  }

  private static MessageDigest digest() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException impossible) {
      throw new AssertionError(impossible);
    }
  }
}
