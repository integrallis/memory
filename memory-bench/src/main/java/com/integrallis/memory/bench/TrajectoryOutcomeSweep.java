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
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import com.integrallis.models.backend.purejava.gguf.GgufParser;
import com.integrallis.models.backend.purejava.tokenizer.GgufTokenizer;
import java.io.BufferedOutputStream;
import java.io.BufferedWriter;
import java.io.DataOutputStream;
import java.io.IOException;
import java.lang.foreign.Arena;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.ToIntFunction;
import java.util.stream.Collectors;

/** Frozen retrieval-only comparison of published successful and failed task memories (#295). */
public final class TrajectoryOutcomeSweep {
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String MODEL = DatasetSweep.shortNames().get("gemma-300m");
  private static final String WEIGHTS =
      "b5ce9d77a3fc4b3b39ccb5643c36777911cc4eb46a66962eadfa3f5f60490d63";
  private static final MemoryScope SCOPE = MemoryScope.of("qualification", "trajectory");
  private static final Instant TIME = Instant.parse("2026-01-01T00:00:00Z");
  private static final RetrievalSettings SETTINGS =
      RetrievalSettings.defaults()
          .semanticOnly()
          .withRecency(1)
          .withoutRecency()
          .withoutDiversity()
          .withImportance(0)
          .withSimilarityFloor(-1);

  private TrajectoryOutcomeSweep() {}

  record Task(
      String population,
      String repo,
      String id,
      int position,
      String problem,
      List<String> gold,
      List<String> files,
      boolean resolved) {}

  record Bounded(
      Task source,
      String memory,
      String query,
      List<String> files,
      int memoryTokens,
      int queryTokens,
      int originalProblemTokens,
      int pathsDropped) {}

  static String prefix(String text, int budget, ToIntFunction<String> tokens) {
    if (tokens.applyAsInt(text) <= budget) return text;
    var points = text.codePoints().toArray();
    int low = 0, high = points.length;
    while (low < high) {
      int middle = (low + high + 1) / 2;
      if (tokens.applyAsInt(new String(points, 0, middle)) <= budget) low = middle;
      else high = middle - 1;
    }
    var value = new String(points, 0, low);
    if (tokens.applyAsInt(value) > budget) throw new IllegalStateException("prefix exceeds budget");
    return value;
  }

  static Bounded bound(Task task, ToIntFunction<String> tokens) {
    var text = "Task:\n" + prefix(task.problem(), 384, tokens) + "\nFiles:\n";
    var files = new ArrayList<String>();
    for (var path : task.files()) {
      if (path.isBlank() || path.contains("\n") || path.contains("\r"))
        throw new IllegalArgumentException("invalid file path");
      if (!files.contains(path) && tokens.applyAsInt(text + path + "\n") <= 512) {
        text += path + "\n";
        files.add(path);
      }
    }
    var query = prefix(task.problem(), 512, tokens);
    if (tokens.applyAsInt(text) > 512) throw new IllegalStateException("record exceeds budget");
    return new Bounded(
        task,
        text,
        query,
        List.copyOf(files),
        tokens.applyAsInt(text),
        tokens.applyAsInt(query),
        tokens.applyAsInt(task.problem()),
        task.files().size() - files.size());
  }

  static List<Bounded> prior(List<Bounded> tasks, Bounded query) {
    var source = query.source();
    return tasks.stream()
        .filter(
            b ->
                b.source().population().equals(source.population())
                    && b.source().repo().equals(source.repo())
                    && b.source().position() < source.position())
        .sorted(Comparator.comparingInt(b -> b.source().position()))
        .toList();
  }

  static List<Bounded> recall(
      List<Bounded> previous,
      Bounded query,
      Map<String, float[]> vectors,
      int dimension,
      String arm,
      int seed) {
    if (!Set.of("A", "S", "F", "L").contains(arm))
      throw new IllegalArgumentException("unknown arm");
    var byId = previous.stream().collect(Collectors.toMap(b -> b.source().id(), b -> b));
    var ordered = new ArrayList<>(previous);
    ordered.sort(Comparator.comparing(b -> b.source().id()));
    Collections.shuffle(ordered, new Random(seed));
    try (var store =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(dimension),
            new Bm25TextIndex(),
            SETTINGS)) {
      for (var memory : ordered) {
        if (arm.equals("S") && !memory.source().resolved()) continue;
        store.remember(
            MemoryRecord.create(
                memory.source().id(),
                SCOPE,
                MemoryType.SEMANTIC,
                memory.memory(),
                Map.of("resolved", Boolean.toString(memory.source().resolved())),
                TIME),
            vector(vectors, memory.memory(), dimension));
      }
      var filter =
          arm.equals("F")
              ? MemoryFilter.any().withMetadata("resolved", "true")
              : MemoryFilter.any();
      return store
          .recall(
              SCOPE,
              query.query(),
              vector(vectors, query.query(), dimension),
              5,
              filter,
              TIME,
              false)
          .stream()
          .map(MemoryRecord::id)
          .map(byId::get)
          .toList();
    }
  }

  static Set<String> files(List<Bounded> recalled) {
    return recalled.stream()
        .flatMap(b -> b.files().stream())
        .collect(Collectors.toCollection(TreeSet::new));
  }

  static double precision(List<Bounded> recalled, Set<String> gold) {
    var files = files(recalled);
    return files.isEmpty()
        ? 0
        : (double) files.stream().filter(gold::contains).count() / files.size();
  }

  private static float[] vector(Map<String, float[]> vectors, String text, int dimension) {
    var vector = vectors.get(EmbeddingCache.digest(text));
    if (vector == null || vector.length != dimension)
      throw new IllegalArgumentException("missing vector");
    double norm = 0;
    for (float value : vector) {
      if (!Float.isFinite(value)) throw new IllegalArgumentException("nonfinite vector");
      norm += value * (double) value;
    }
    if (norm == 0) throw new IllegalArgumentException("zero vector");
    return vector;
  }

  /**
   * Embeds fresh bounded inputs, then runs the frozen exact-retrieval arms.
   *
   * @param args prepared input JSON, new output JSONL, cached GGUF, protocol, new private cache
   *     directory
   * @throws IOException if evidence cannot be read or written
   */
  public static void main(String[] args) throws IOException {
    if (args.length != 5)
      throw new IllegalArgumentException("expected inputs, output, GGUF, protocol, cache");
    var commit = System.getProperty("trajectory.commit", "");
    if (!commit.matches("[0-9a-f]{40}"))
      throw new IllegalArgumentException("source commit required");
    var input = Path.of(args[0]);
    var output = Path.of(args[1]);
    var weights = Path.of(args[2]);
    var protocol = Path.of(args[3]);
    var directory = Path.of(args[4]);
    if (Files.exists(output) || Files.exists(directory))
      throw new IllegalArgumentException("refusing to overwrite evidence");
    if (!WEIGHTS.equals(sha(weights))) throw new IllegalArgumentException("weight hash mismatch");
    var inputJson = JSON.readTree(input.toFile());
    var tasks = new ArrayList<Task>();
    var identities = new TreeSet<String>();
    var positions = new TreeSet<String>();
    for (var node : inputJson.path("tasks")) {
      var task = JSON.treeToValue(node, Task.class);
      if (task.id().isBlank()
          || task.problem().isBlank()
          || task.gold().isEmpty()
          || task.position() < 0
          || !identities.add(task.population() + ":" + task.id())
          || !positions.add(task.population() + ":" + task.repo() + ":" + task.position()))
        throw new IllegalArgumentException("invalid task identity or input");
      tasks.add(task);
    }
    var population =
        tasks.stream()
            .collect(Collectors.groupingBy(Task::population, TreeMap::new, Collectors.counting()));
    if (!population.equals(Map.of("python", 273L, "java", 43L)))
      throw new IllegalArgumentException("wrong population");
    Files.createDirectory(directory);
    Files.createDirectories(output.toAbsolutePath().getParent());
    var bounded = new ArrayList<Bounded>();
    try (var arena = Arena.ofConfined()) {
      var tokenizer = GgufTokenizer.fromMetadata(GgufParser.parse(weights, arena).metadata());
      ToIntFunction<String> count = text -> tokenizer.encode(text).length;
      for (var task : tasks) {
        bounded.add(bound(task, count));
        if (count.applyAsInt("\nStatus: " + (task.resolved() ? "resolved" : "unresolved")) > 8)
          throw new IllegalStateException("status exceeds reserved allowance");
      }
    }
    var privateInput = directory.resolve("bounded-inputs.json");
    Files.writeString(
        privateInput, JSON.writeValueAsString(bounded) + "\n", StandardOpenOption.CREATE_NEW);
    var cache = EmbeddingCache.fileFor(directory, MODEL, 768);
    var metadata = new LinkedHashMap<String, Object>();
    metadata.put("kind", "start");
    metadata.put("sourceCommit", commit);
    metadata.put("startedUtc", Instant.now().toString());
    metadata.put("protocolSha256", sha(protocol));
    metadata.put("inputSha256", sha(input));
    metadata.put("boundedInputSha256", sha(privateInput));
    metadata.put("datasetSha256", inputJson.path("input_sha256"));
    metadata.put("artifactManifestSha256", inputJson.path("artifact_manifest_sha256"));
    metadata.put("statusSha256", inputJson.path("status_sha256"));
    metadata.put("missingReports", inputJson.path("missing_reports"));
    metadata.put("model", MODEL);
    metadata.put("weightsSha256", WEIGHTS);
    metadata.put("dimension", 768);
    metadata.put("prefixes", "none");
    metadata.put("workers", 1);
    metadata.put("settings", SETTINGS);
    metadata.put("timestamp", TIME.toString());
    metadata.put("touch", false);
    metadata.put("java", System.getProperty("java.runtime.version"));
    metadata.put("os", System.getProperty("os.name") + " " + System.getProperty("os.version"));
    metadata.put("arch", System.getProperty("os.arch"));
    metadata.put("processors", Runtime.getRuntime().availableProcessors());
    metadata.put("maxHeapBytes", Runtime.getRuntime().maxMemory());
    metadata.put("runtimeArtifacts", runtimeArtifacts());
    try (var writer = Files.newBufferedWriter(output, StandardOpenOption.CREATE_NEW)) {
      line(writer, metadata);
      writeVectors(bounded, cache);
      var vectors = EmbeddingCache.readRecords(cache);
      var cacheHash = sha(cache);
      line(writer, Map.of("kind", "cache", "sha256", cacheHash, "vectors", vectors.size()));
      int observations = 0;
      for (var query : bounded) {
        var previous = prior(bounded, query);
        var diagnostic = new LinkedHashMap<String, Object>();
        diagnostic.put("kind", "task");
        diagnostic.put("population", query.source().population());
        diagnostic.put("repo", query.source().repo());
        diagnostic.put("id", query.source().id());
        diagnostic.put("position", query.source().position());
        diagnostic.put("eligible", previous.size() >= 5);
        diagnostic.put("previous", previous.stream().map(b -> b.source().id()).toList());
        diagnostic.put("resolved", query.source().resolved());
        diagnostic.put("files", query.files());
        diagnostic.put("gold", query.source().gold());
        diagnostic.put("memorySha256", EmbeddingCache.digest(query.memory()));
        diagnostic.put("querySha256", EmbeddingCache.digest(query.query()));
        diagnostic.put("memoryTokens", query.memoryTokens());
        diagnostic.put("queryTokens", query.queryTokens());
        diagnostic.put("originalProblemTokens", query.originalProblemTokens());
        diagnostic.put("pathsDropped", query.pathsDropped());
        line(writer, diagnostic);
        if (previous.size() < 5) continue;
        for (int seed : List.of(1, 2, 3)) {
          var arms = new TreeMap<String, List<Bounded>>();
          for (var arm : List.of("A", "S", "F", "L"))
            arms.put(arm, recall(previous, query, vectors, 768, arm, seed));
          if (!arms.get("A").equals(arms.get("L")) || !arms.get("S").equals(arms.get("F")))
            throw new IllegalStateException("equivalent arms disagree");
          for (var entry : arms.entrySet()) {
            var recalled = entry.getValue();
            var gold = new TreeSet<>(query.source().gold());
            var hitCount = files(recalled).stream().filter(gold::contains).count();
            var row = new LinkedHashMap<String, Object>();
            row.put("kind", "observation");
            row.put("population", query.source().population());
            row.put("repo", query.source().repo());
            row.put("query", query.source().id());
            row.put("seed", seed);
            row.put("arm", entry.getKey());
            row.put("ids", recalled.stream().map(b -> b.source().id()).toList());
            row.put("precision", precision(recalled, gold));
            row.put("fileRecall", (double) hitCount / gold.size());
            row.put("hit", hitCount > 0);
            row.put("files", files(recalled));
            row.put(
                "unresolvedSlots", recalled.stream().filter(b -> !b.source().resolved()).count());
            row.put("returnedSlots", recalled.size());
            row.put("tokens", recalled.stream().mapToInt(Bounded::memoryTokens).sum());
            if (entry.getKey().equals("L"))
              row.put(
                  "renderedStatuses",
                  recalled.stream()
                      .map(b -> b.source().resolved() ? "resolved" : "unresolved")
                      .toList());
            line(writer, row);
            observations++;
          }
        }
      }
      if (!cacheHash.equals(sha(cache)))
        throw new IllegalStateException("cache changed during retrieval");
      line(
          writer,
          Map.of(
              "kind",
              "complete",
              "observations",
              observations,
              "finishedUtc",
              Instant.now().toString(),
              "cacheSha256",
              cacheHash));
    }
  }

  private static void writeVectors(List<Bounded> tasks, Path cache) throws IOException {
    var texts = new TreeMap<String, String>();
    for (var task : tasks) {
      texts.put(EmbeddingCache.digest(task.memory()), task.memory());
      texts.put(EmbeddingCache.digest(task.query()), task.query());
    }
    try (var embedder = ParallelEmbedder.open(MODEL, 1);
        var output =
            new DataOutputStream(
                new BufferedOutputStream(
                    Files.newOutputStream(cache, StandardOpenOption.CREATE_NEW)))) {
      if (embedder.dimension() != 768 || embedder.workerCount() != 1)
        throw new IllegalStateException("wrong embedding runtime");
      int done = 0;
      for (var entry : texts.entrySet()) {
        var vector = embedder.embed(entry.getValue());
        if (vector.length != 768) throw new IllegalStateException("wrong vector dimension");
        for (float value : vector)
          if (!Float.isFinite(value)) throw new IllegalStateException("nonfinite vector");
        output.writeUTF(entry.getKey());
        output.writeInt(vector.length);
        for (float value : vector) output.writeFloat(value);
        output.flush();
        if (++done % 16 == 0)
          System.out.printf("Prepared %d/%d trajectory vectors%n", done, texts.size());
      }
      if (embedder.truncatedCount() != 0)
        throw new IllegalStateException("bounded inputs unexpectedly truncated");
    }
  }

  private static void line(BufferedWriter writer, Object value) throws IOException {
    writer.write(JSON.writeValueAsString(value));
    writer.newLine();
    writer.flush();
  }

  private static Map<String, String> runtimeArtifacts() throws IOException {
    var root = Path.of("").toAbsolutePath();
    var result = new TreeMap<String, String>();
    for (var entry : System.getProperty("java.class.path").split(java.io.File.pathSeparator)) {
      var path = Path.of(entry).toAbsolutePath().normalize();
      if (Files.isDirectory(path)) {
        if (!path.startsWith(root))
          throw new IllegalStateException("runtime directory outside checkout");
        try (var files = Files.walk(path)) {
          for (var file : files.filter(Files::isRegularFile).toList())
            result.put(root.relativize(file).toString().replace('\\', '/'), sha(file));
        }
      } else if (Files.isRegularFile(path)) {
        var key = "jars/" + path.getFileName();
        var hash = sha(path);
        var old = result.putIfAbsent(key, hash);
        if (old != null && !old.equals(hash))
          throw new IllegalStateException("runtime jar name conflict");
      }
    }
    return result;
  }

  private static String sha(Path path) throws IOException {
    try {
      var digest = MessageDigest.getInstance("SHA-256");
      try (var input = Files.newInputStream(path)) {
        var buffer = new byte[65536];
        for (int n; (n = input.read(buffer)) != -1; ) digest.update(buffer, 0, n);
      }
      return HexFormat.of().formatHex(digest.digest());
    } catch (NoSuchAlgorithmException impossible) {
      throw new AssertionError(impossible);
    }
  }
}
