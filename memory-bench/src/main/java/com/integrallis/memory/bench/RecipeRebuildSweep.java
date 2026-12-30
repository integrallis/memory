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
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.inference.EmbedderIdentity;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.bench.dataset.DatasetSource;
import com.integrallis.memory.bench.dataset.EvalSet;
import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.inference.ModelJarsEmbedder;
import com.integrallis.memory.store.vectors.EmbeddingRecipes;
import com.integrallis.memory.store.vectors.EmbeddingSpaceMismatchException;
import com.integrallis.memory.store.vectors.VectorCollectionIndex;
import com.integrallis.models.backend.purejava.gguf.GgufParser;
import com.integrallis.models.backend.purejava.tokenizer.GgufTokenizer;
import java.io.IOException;
import java.lang.foreign.Arena;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import org.modeljars.ModelJar;
import org.modeljars.ModelJarInstaller;
import org.modeljars.ModelJarRegistry;

/** A native published scope through the documented full embedding-recipe rebuild path. */
public final class RecipeRebuildSweep {
  private static final String A =
      "org.modeljars.huggingface:second-state.all-minilm-l6-v2-embedding-gguf.q4_k_m:2.0.0-q4_k_m.2";
  private static final String B =
      "org.modeljars.huggingface:second-state.all-minilm-l6-v2-embedding-gguf.q5_0:2.0.0-q5_0.2";
  private static final Instant NOW = EvalSet.TIMELESS;
  private static final MemoryScope SCOPE = MemoryScope.of("bench", "native-hotpot");
  private static final Principal SELF = Principal.user("native-hotpot", "bench");

  private RecipeRebuildSweep() {}

  private static final class Counted implements Embedder {
    private final Embedder delegate;
    private int calls;

    Counted(Embedder delegate) {
      this.delegate = delegate;
    }

    @Override
    public float[] embed(String text) {
      calls++;
      return delegate.embed(text);
    }

    @Override
    public int dimension() {
      return delegate.dimension();
    }

    @Override
    public Optional<EmbedderIdentity> identity() {
      return delegate.identity();
    }
  }

  private static Memory open(Counted embedder, Path directory, VectorCollectionIndex index) {
    return Memory.builder()
        .embedder(embedder)
        .persistentIn(directory)
        .vectorIndex(index)
        .clock(Clock.fixed(NOW, ZoneOffset.UTC))
        .build();
  }

  private static void ingest(Memory memory, EvalSet.Query query) {
    query
        .documents()
        .forEach(
            (id, text) ->
                memory.remember(
                    SELF,
                    MemoryRecord.create(
                        id, SCOPE, "semantic", text, Map.of("authority", "IMPORT"), NOW)));
  }

  private static Map<String, float[]> vectors(VectorCollectionIndex index, EvalSet.Query query) {
    var result = new TreeMap<String, float[]>();
    query
        .documents()
        .keySet()
        .forEach(id -> result.put(id, index.vectorOf(SCOPE, id).orElseThrow()));
    return result;
  }

  static void requireVectors(Map<String, float[]> expected, Map<String, float[]> actual) {
    require(expected.keySet().equals(actual.keySet()), "vector inventory mismatch");
    for (var id : expected.keySet()) {
      float[] a = expected.get(id), b = actual.get(id);
      require(a.length == b.length, "vector dimension mismatch");
      for (int i = 0; i < a.length; i++)
        require(
            Float.isFinite(a[i]) && Float.isFinite(b[i]) && Math.abs(a[i] - b[i]) <= 1e-6,
            "vector oracle mismatch");
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) throw new IllegalStateException(message);
  }

  private static String hash(byte[] value) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value));
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
  }

  private static Map<String, String> files(Path directory) throws IOException {
    var result = new TreeMap<String, String>();
    try (var paths = Files.walk(directory)) {
      for (Path path : paths.filter(Files::isRegularFile).toList())
        result.put(directory.relativize(path).toString(), hash(Files.readAllBytes(path)));
    }
    return result;
  }

  private static Map<String, Object> model(String coordinate, EvalSet.Query query)
      throws IOException {
    Path weights =
        new ModelJarInstaller(ModelJarRegistry.fromClasspath()).install(ModelJar.of(coordinate));
    var tokens = new TreeMap<String, Integer>();
    try (var arena = Arena.ofConfined()) {
      var tokenizer = GgufTokenizer.fromMetadata(GgufParser.parse(weights, arena).metadata());
      query.documents().forEach((id, text) -> tokens.put(id, tokenizer.encode(text).length));
      tokens.put("<query>", tokenizer.encode(query.text()).length);
    }
    // Read the artifact as a stream rather than allocating the weights on heap.
    String digest;
    try (var stream = Files.newInputStream(weights)) {
      var sha = MessageDigest.getInstance("SHA-256");
      byte[] buffer = new byte[1024 * 1024];
      for (int count; (count = stream.read(buffer)) >= 0; ) sha.update(buffer, 0, count);
      digest = HexFormat.of().formatHex(sha.digest());
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
    return Map.of("coordinate", coordinate, "weightsSha256", digest, "tokens", tokens);
  }

  private static void write(Path output, Map<String, Object> data) throws IOException {
    Files.writeString(
        output,
        new ObjectMapper().writerWithDefaultPrettyPrinter().writeValueAsString(data) + "\n");
  }

  /** Runs one fresh JVM replicate; the runner owns idle preflight and runtime provenance. */
  public static void main(String[] args) throws Exception {
    if (args.length != 2)
      throw new IllegalArgumentException("new output directory and measured source required");
    Path out = Path.of(args[0]);
    Files.createDirectory(out);
    var source = DatasetSource.named("hotpotqa");
    Path dataset = source.resolve();
    var query = DatasetSweep.load("hotpotqa", dataset, 1).queries().getFirst();
    var report = new LinkedHashMap<String, Object>();
    report.put("sourceCommit", args[1]);
    report.put("startedUtc", Instant.now().toString());
    report.put("datasetSha256", source.sha256());
    report.put("queryId", query.id());
    report.put("querySha256", hash(query.text().getBytes(StandardCharsets.UTF_8)));
    report.put("documentCount", query.documents().size());
    var texts = new TreeMap<String, String>();
    query
        .documents()
        .forEach((id, text) -> texts.put(id, hash(text.getBytes(StandardCharsets.UTF_8))));
    report.put("documentSha256", texts);
    report.put("modelA", model(A, query));
    report.put("modelB", model(B, query));
    report.put("java", System.getProperty("java.runtime.version"));
    report.put("maxHeapBytes", Runtime.getRuntime().maxMemory());
    Path state = out.resolve("state"), vectorRoot = state.resolve("vectors");
    var recipeA = EmbeddingRecipes.of(EmbedderIdentity.ofCoordinate(A), 384);
    var recipeB = EmbeddingRecipes.of(EmbedderIdentity.ofCoordinate(B), 384);
    report.put("recipeA", recipeA.recipeHash());
    report.put("recipeB", recipeB.recipeHash());
    write(out.resolve("partial.json"), report);
    long began = System.nanoTime();
    try (var rawA = ModelJarsEmbedder.open(A)) {
      report.put("modelAReadyNanos", System.nanoTime() - began);
      var counted = new Counted(rawA);
      try (var memory =
          open(counted, state, VectorCollectionIndex.persistentIn(vectorRoot, recipeA))) {
        ingest(memory, query);
        require(
            counted.calls == query.documents().size(),
            "A did not embed each native record exactly once");
        report.put("initialEmbeddingCalls", counted.calls);
      }
    }
    var beforeRefusal = files(vectorRoot);
    boolean refused = false;
    try (var ignored = VectorCollectionIndex.persistentIn(vectorRoot, recipeB)) {
      throw new IllegalStateException("B opened A's collection");
    } catch (EmbeddingSpaceMismatchException expected) {
      require(
          expected.getMessage().contains(recipeA.recipeHash())
              && expected.getMessage().contains(recipeB.recipeHash()),
          "refusal omits recipe identities");
      refused = true;
    }
    require(refused && beforeRefusal.equals(files(vectorRoot)), "refusal changed index files");
    report.put("refusalPreservedIndex", true);
    began = System.nanoTime();
    try (var rawB = ModelJarsEmbedder.open(B)) {
      report.put("modelBReadyNanos", System.nanoTime() - began);
      var counted = new Counted(rawB);
      long start = System.nanoTime();
      var rebuiltIndex = VectorCollectionIndex.rebuildIn(vectorRoot, recipeB, 8);
      long recreated = System.nanoTime();
      require(rebuiltIndex.size() == 0, "old vectors survived rebuild");
      Map<String, float[]> rebuilt;
      List<String> returned;
      try (var memory = open(counted, state, rebuiltIndex)) {
        int rebuiltCount = memory.reindexAll();
        long done = System.nanoTime();
        require(
            rebuiltCount == query.documents().size() && counted.calls == rebuiltCount,
            "partial or repeated rebuild");
        report.put("recreatedNanos", recreated - start);
        report.put("reindexAndOpenNanos", done - recreated);
        report.put("totalRebuildNanos", done - start);
        report.put("reindexed", rebuiltCount);
        report.put("rebuildEmbeddingCalls", counted.calls);
        report.put("servingRecipe", memory.engine().embeddingSpace());
        for (var entry : query.documents().entrySet())
          require(
              memory
                  .get(SELF, SCOPE, entry.getKey())
                  .orElseThrow()
                  .content()
                  .equals(entry.getValue()),
              "source content changed");
        rebuilt = vectors(rebuiltIndex, query);
        returned =
            memory.recall(SELF, SCOPE, query.text(), 5).stream().map(MemoryRecord::id).toList();
      }
      Path fresh = out.resolve("fresh-b");
      var freshIndex = VectorCollectionIndex.persistentIn(fresh.resolve("vectors"), recipeB);
      try (var memory = open(counted, fresh, freshIndex)) {
        ingest(memory, query);
        requireVectors(rebuilt, vectors(freshIndex, query));
        require(
            returned.equals(
                memory.recall(SELF, SCOPE, query.text(), 5).stream()
                    .map(MemoryRecord::id)
                    .toList()),
            "fresh B ranking differs");
      }
      report.put("freshBParity", true);
      report.put("returnedIds", returned);
      counted.calls = 0;
      var reopened = VectorCollectionIndex.persistentIn(vectorRoot, recipeB);
      try (var memory = open(counted, state, reopened)) {
        require(memory.reindexAll() == 0 && counted.calls == 0, "cold reopen re-embeds records");
        requireVectors(rebuilt, vectors(reopened, query));
        report.put("reopenEmbeddingCalls", counted.calls);
      }
    }
    try (var ignored = VectorCollectionIndex.persistentIn(vectorRoot, recipeA)) {
      throw new IllegalStateException("A reopened rebuilt B collection");
    } catch (EmbeddingSpaceMismatchException expected) {
      report.put("oldRecipeRefusedAfterRebuild", true);
    }
    report.put("finishedUtc", Instant.now().toString());
    report.put("status", "pass");
    Files.writeString(
        out.resolve("result.json"),
        new ObjectMapper().writerWithDefaultPrettyPrinter().writeValueAsString(report) + "\n",
        StandardOpenOption.CREATE_NEW);
  }
}
