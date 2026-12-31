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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.integrallis.memory.api.admission.AdmissionDecision;
import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.MemoryGovernor;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.inference.ModelJarsEmbedder;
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
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.modeljars.ModelJar;
import org.modeljars.ModelJars;
import org.modeljars.ModelLoadOptions;

/**
 * Frozen #389 selection of the near-duplicate gate's two cuts
 * (benchmark-results/2026-12-30-near-duplicate-cuts/PROTOCOL.md): every dev pair through the actual
 * gate at every grid point, then the held-out arms.
 */
public final class NearDuplicateCutsSweep {
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String CORPUS_SHA =
      "dd1392392e1dba6420c59fd738f8c24b27ba6e87b523d1d934ecd1b9a85e6dee";
  private static final Map<String, String> TIERS =
      Map.of(
          "gemma", "org.modeljars.huggingface:ggml-org.embeddinggemma-300m-gguf.q8_0:3.0.0-q8_0.1",
          "minilm",
              "org.modeljars.huggingface:second-state.all-minilm-l6-v2-embedding-gguf.q4_k_m:2.0.0-q4_k_m.2");
  private static final int COSINES = 51; // 0.50, 0.51, ..., 1.00
  private static final int JACCARDS = 21; // 0.00, 0.05, ..., 1.00
  private static final List<String> DUPLICATE_SOURCES =
      List.of("paws-wiki-validation", "mquake-cf-3k-v2");
  private static final MemoryScope SCOPE = MemoryScope.of("qualification", "near-duplicate-cuts");
  private static final Instant AT = Instant.parse("2026-12-30T00:00:00Z");
  private static final MemoryStore.CandidateAccess ACCESS =
      MemoryStore.CandidateAccess.system("frozen near-duplicate cut selection");

  private NearDuplicateCutsSweep() {}

  static double cosineCut(int index) {
    return (50 + index) / 100.0;
  }

  static double jaccardCut(int index) {
    return index * 5 / 100.0;
  }

  /**
   * Runs one embedder tier.
   *
   * @param args cached corpus, pairs.json, tier ({@code gemma} first, then {@code minilm}), new
   *     output JSONL, and for {@code minilm} the completed gemma observations
   * @throws Exception if evidence cannot be read or written, or a row fails
   */
  public static void main(String[] args) throws Exception {
    if (args.length < 4) throw new IllegalArgumentException("corpus, pairs, tier, output");
    String commit = System.getProperty("admission.commit", "");
    if (!commit.matches("[0-9a-f]{40}")) throw new IllegalArgumentException("source head required");
    byte[] corpusBytes = Files.readAllBytes(Path.of(args[0]));
    if (!sha(corpusBytes).equals(CORPUS_SHA))
      throw new IllegalArgumentException("corpus digest changed");
    byte[] pairBytes = Files.readAllBytes(Path.of(args[1]));
    String tier = args[2];
    String coordinate = TIERS.get(tier);
    if (coordinate == null) throw new IllegalArgumentException("tier must be gemma or minilm");
    double[] primaryCuts = null;
    if (tier.equals("minilm")) {
      if (args.length != 5) throw new IllegalArgumentException("minilm needs gemma's observations");
      primaryCuts = completedSelection(Path.of(args[4]));
    }
    List<JsonNode> pairs = validatedPairs(JSON.readTree(corpusBytes), JSON.readTree(pairBytes));
    Path output = Path.of(args[3]);
    Files.createDirectories(output.toAbsolutePath().getParent());
    try (var writer =
        Files.newBufferedWriter(output, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW)) {
      var start = new LinkedHashMap<String, Object>();
      start.put("kind", "start");
      start.put("source", commit);
      start.put("corpusSha256", CORPUS_SHA);
      start.put("pairsSha256", sha(pairBytes));
      start.put("tier", tier);
      start.put("model", coordinate);
      start.put("pairs", pairs.size());
      start.put("java", System.getProperty("java.runtime.version"));
      start.put("os", System.getProperty("os.name") + " " + System.getProperty("os.version"));
      start.put("arch", System.getProperty("os.arch"));
      start.put("offline", true);
      line(writer, start);
      line(writer, Map.of("kind", "runtime-artifacts", "sha256", runtimeArtifacts()));
      try (var runtime =
              ModelJars.openEmbeddingRuntime(
                  ModelJar.of(coordinate), ModelLoadOptions.builder().offline(true).build());
          var embedder = new ModelJarsEmbedder(runtime.model(), coordinate)) {
        line(
            writer,
            Map.of(
                "kind",
                "model",
                "weightSha256",
                runtime.descriptor().sha256().orElseThrow(),
                "backend",
                runtime.model().getClass().getName(),
                "dimension",
                embedder.dimension()));
        var embedded = new ArrayList<float[][]>();
        for (JsonNode pair : pairs) {
          embedded.add(
              new float[][] {
                embedder.embed(pair.path("incumbent").asText()),
                embedder.embed(pair.path("claim").asText())
              });
        }
        Map<Integer, long[]> devBitmaps = devGrid(pairs, embedded, writer);
        double[] selected = select(pairs, devBitmaps);
        var selection = new LinkedHashMap<String, Object>();
        selection.put("kind", "selection");
        selection.put("cosine", selected[0]);
        selection.put("jaccard", selected[1]);
        selection.put("score", selected[2]);
        line(writer, selection);
        double[] cuts = primaryCuts != null ? primaryCuts : selected;
        Map<String, double[]> arms = new LinkedHashMap<>();
        arms.put("exact-hash", null);
        arms.put("selected", new double[] {cuts[0], cuts[1]});
        arms.put("shared-0.85", new double[] {0.85, 0.85});
        arms.put("cosine-0.85", new double[] {0.85, cuts[1]});
        int heldout = 0;
        for (int i = 0; i < pairs.size(); i++) {
          JsonNode pair = pairs.get(i);
          if (!pair.path("split").asText().equals("heldout")) continue;
          heldout++;
          for (var arm : arms.entrySet()) {
            var row = new LinkedHashMap<String, Object>();
            row.put("kind", "heldout");
            row.put("id", pair.path("id").asText());
            row.put("arm", arm.getKey());
            row.put("cosine", arm.getValue() == null ? null : arm.getValue()[0]);
            row.put("jaccard", arm.getValue() == null ? null : arm.getValue()[1]);
            row.put(
                "outcome",
                outcome(
                    pair.path("incumbent").asText(),
                    pair.path("claim").asText(),
                    embedded.get(i)[0],
                    embedded.get(i)[1],
                    arm.getValue()));
            line(writer, row);
          }
        }
        String[][] synthetic = {
          {"ac2", "Jordan prefers email", "Jordan prefers phone"},
          {"ac3", "Jordan prefers email", "Staging db restored Sunday"}
        };
        for (String[] example : synthetic) {
          float[] a = embedder.embed(example[1]);
          float[] b = embedder.embed(example[2]);
          for (String arm : List.of("selected", "cosine-0.85")) {
            var row = new LinkedHashMap<String, Object>();
            row.put("kind", "synthetic");
            row.put("example", example[0]);
            row.put("arm", arm);
            row.put("embeddingCosine", cosine(a, b));
            row.put("outcome", outcome(example[1], example[2], a, b, arms.get(arm)));
            line(writer, row);
          }
        }
        line(
            writer,
            Map.of(
                "kind",
                "complete",
                "pairs",
                pairs.size(),
                "dev",
                devBitmaps.size(),
                "heldout",
                heldout,
                "heldoutObservations",
                heldout * arms.size()));
      }
    }
  }

  /** Every dev pair at every grid point, through the gate; one bitmap line per pair. */
  private static Map<Integer, long[]> devGrid(
      List<JsonNode> pairs, List<float[][]> embedded, BufferedWriter w)
      throws IOException, InterruptedException, ExecutionException {
    var dev = new ArrayList<Integer>();
    for (int i = 0; i < pairs.size(); i++) {
      if (pairs.get(i).path("split").asText().equals("dev")) dev.add(i);
    }
    var futures = new ArrayList<Future<long[]>>();
    try (var pool = Executors.newFixedThreadPool(4)) {
      for (int index : dev) {
        JsonNode pair = pairs.get(index);
        float[][] vectors = embedded.get(index);
        futures.add(
            pool.submit(
                () -> {
                  var rows = new long[JACCARDS];
                  for (int j = 0; j < JACCARDS; j++) {
                    for (int c = 0; c < COSINES; c++) {
                      String result =
                          outcome(
                              pair.path("incumbent").asText(),
                              pair.path("claim").asText(),
                              vectors[0],
                              vectors[1],
                              new double[] {cosineCut(c), jaccardCut(j)});
                      if (result.equals("semantic-refusal")) rows[j] |= 1L << c;
                    }
                  }
                  return rows;
                }));
      }
      var bitmaps = new LinkedHashMap<Integer, long[]>();
      for (int k = 0; k < dev.size(); k++) {
        long[] rows = futures.get(k).get();
        JsonNode pair = pairs.get(dev.get(k));
        float[][] vectors = embedded.get(dev.get(k));
        var row = new LinkedHashMap<String, Object>();
        row.put("kind", "dev");
        row.put("id", pair.path("id").asText());
        row.put("embeddingCosine", cosine(vectors[0], vectors[1]));
        row.put("refused", rows);
        line(w, row);
        bitmaps.put(dev.get(k), rows);
      }
      return bitmaps;
    }
  }

  /** The protocol's score over the grid; ties to the higher cosine cut, then Jaccard cut. */
  private static double[] select(List<JsonNode> pairs, Map<Integer, long[]> dev) {
    double best = Double.NEGATIVE_INFINITY;
    double[] chosen = null;
    for (int c = COSINES - 1; c >= 0; c--) {
      for (int j = JACCARDS - 1; j >= 0; j--) {
        double score = 0;
        for (String source : DUPLICATE_SOURCES) {
          int dup = 0, dupRefused = 0, other = 0, otherRefused = 0;
          for (var entry : dev.entrySet()) {
            JsonNode pair = pairs.get(entry.getKey());
            if (!pair.path("source").asText().equals(source)) continue;
            boolean refused = (entry.getValue()[j] & (1L << c)) != 0;
            if (pair.path("duplicate").asBoolean()) {
              dup++;
              if (refused) dupRefused++;
            } else {
              other++;
              if (refused) otherRefused++;
            }
          }
          if (dup == 0 || other == 0) throw new IllegalStateException("empty stratum " + source);
          score += ((double) dupRefused / dup - (double) otherRefused / other) / 2;
        }
        // Strictly greater: iteration runs from the highest cuts down, so ties keep the higher.
        if (score > best + 1e-12) {
          best = score;
          chosen = new double[] {cosineCut(c), jaccardCut(j), score};
        }
      }
    }
    return chosen;
  }

  private static double[] completedSelection(Path gemma) throws IOException {
    var lines = Files.readAllLines(gemma, StandardCharsets.UTF_8);
    if (lines.isEmpty() || !JSON.readTree(lines.getLast()).path("kind").asText().equals("complete"))
      throw new IllegalStateException("the gemma stage has not completed: " + gemma);
    if (!JSON.readTree(lines.getFirst()).path("tier").asText().equals("gemma"))
      throw new IllegalStateException("not the gemma stage: " + gemma);
    for (String text : lines) {
      JsonNode row = JSON.readTree(text);
      if (row.path("kind").asText().equals("selection"))
        return new double[] {row.path("cosine").asDouble(), row.path("jaccard").asDouble()};
    }
    throw new IllegalStateException("no selection in " + gemma);
  }

  private static List<JsonNode> validatedPairs(JsonNode corpus, JsonNode selected) {
    var byId = new HashMap<String, JsonNode>();
    corpus.path("rows").forEach(row -> byId.put(row.path("id").asText(), row));
    var pairs = new ArrayList<JsonNode>();
    var seen = new java.util.HashSet<String>();
    for (JsonNode entry : selected) {
      String id = entry.path("id").asText();
      JsonNode row = byId.get(id);
      if (row == null || !seen.add(id))
        throw new IllegalArgumentException("missing/duplicate: " + id);
      for (String field : List.of("incumbent", "claim")) {
        String text = row.path(field).asText("");
        if (text.isBlank()
            || !sha(text.getBytes(StandardCharsets.UTF_8))
                .equals(entry.path(field + "_sha256").asText()))
          throw new IllegalArgumentException("changed text: " + id);
      }
      if (!row.path("split").asText().equals(entry.path("split").asText())
          || !row.path("source").asText().equals(entry.path("source").asText())
          || !row.path("labels").path("duplicate").equals(entry.path("duplicate"))
          || !row.path("labels").path("contradiction").equals(entry.path("contradiction")))
        throw new IllegalArgumentException("changed labels: " + id);
      var pair = JSON.createObjectNode();
      pair.put("id", id);
      pair.put("split", row.path("split").asText());
      pair.put("source", row.path("source").asText());
      pair.put("duplicate", row.path("labels").path("duplicate").asBoolean());
      pair.put("incumbent", row.path("incumbent").asText());
      pair.put("claim", row.path("claim").asText());
      pairs.add(pair);
    }
    if (pairs.isEmpty()) throw new IllegalArgumentException("no pairs");
    return pairs;
  }

  /** One pair through the gate in fresh stores; {@code cuts == null} switches the gate off. */
  private static String outcome(
      String incumbent, String candidate, float[] a, float[] b, double[] cuts) {
    var settings =
        AdmissionSettings.defaults()
            .withoutContradictionDetection()
            .withoutSemanticDedup()
            .withSemanticNearDuplicateRejection(
                cuts != null,
                cuts == null ? AdmissionSettings.DEFAULT_NEAR_DUPLICATE_REJECTION_COSINE : cuts[0],
                cuts == null
                    ? AdmissionSettings.DEFAULT_NEAR_DUPLICATE_REJECTION_JACCARD
                    : cuts[1]);
    try (var store =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(a.length),
            new Bm25TextIndex(),
            RetrievalSettings.defaults())) {
      var first =
          store.admit(
              MemoryRecord.create("incumbent", SCOPE, MemoryType.SEMANTIC, incumbent, Map.of(), AT),
              a,
              settings,
              MemoryGovernor.none(),
              AT,
              ACCESS);
      if (!(first instanceof AdmissionDecision.Admitted))
        throw new IllegalStateException("incumbent was not admitted");
      var decision =
          store.admit(
              MemoryRecord.create("candidate", SCOPE, MemoryType.SEMANTIC, candidate, Map.of(), AT),
              b,
              settings,
              MemoryGovernor.none(),
              AT,
              ACCESS);
      String result;
      if (decision instanceof AdmissionDecision.Admitted) result = "admitted";
      else if (decision instanceof AdmissionDecision.ExactDuplicate) result = "exact-duplicate";
      else if (decision instanceof AdmissionDecision.Refused refused
          && refused.reason().startsWith("semantic near-duplicate of "))
        result = "semantic-refusal";
      else throw new IllegalStateException("unexpected outcome: " + decision.getClass().getName());
      if (store.get(SCOPE, "candidate").isPresent() != result.equals("admitted"))
        throw new IllegalStateException("outcome does not match stored candidate");
      return result;
    }
  }

  private static double cosine(float[] a, float[] b) {
    double dot = 0, na = 0, nb = 0;
    for (int i = 0; i < a.length; i++) {
      dot += a[i] * b[i];
      na += a[i] * a[i];
      nb += b[i] * b[i];
    }
    return dot / Math.sqrt(na * nb);
  }

  private static Map<String, String> runtimeArtifacts() throws IOException {
    var artifacts = new TreeMap<String, String>();
    for (String entry : System.getProperty("java.class.path").split(java.io.File.pathSeparator)) {
      Path file = Path.of(entry);
      if (Files.isRegularFile(file) && entry.endsWith(".jar")) {
        String name = file.getFileName().toString();
        String digest = sha(Files.readAllBytes(file));
        String previous = artifacts.putIfAbsent(name, digest);
        if (previous != null && !previous.equals(digest))
          throw new IllegalStateException("different runtime artifacts share a name: " + name);
      }
    }
    return artifacts;
  }

  private static String sha(byte[] bytes) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (NoSuchAlgorithmException impossible) {
      throw new AssertionError(impossible);
    }
  }

  private static void line(BufferedWriter writer, Map<String, ?> row) throws IOException {
    writer.write(JSON.writeValueAsString(row));
    writer.newLine();
    writer.flush();
  }
}
