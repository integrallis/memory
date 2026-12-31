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
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.modeljars.ModelJar;
import org.modeljars.ModelJars;
import org.modeljars.ModelLoadOptions;

/** Frozen #389 comparison of the actual admission prefilter on published labelled pairs. */
public final class NearDuplicateAdmissionSweep {
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String CORPUS_SHA =
      "dd1392392e1dba6420c59fd738f8c24b27ba6e87b523d1d934ecd1b9a85e6dee";
  private static final String MODEL =
      "org.modeljars.huggingface:second-state.all-minilm-l6-v2-embedding-gguf.q4_k_m:2.0.0-q4_k_m.2";
  private static final MemoryScope SCOPE = MemoryScope.of("qualification", "near-duplicate");
  private static final Instant AT = Instant.parse("2026-12-27T00:00:00Z");
  private static final MemoryStore.CandidateAccess ACCESS =
      MemoryStore.CandidateAccess.system("frozen labelled admission experiment");

  private NearDuplicateAdmissionSweep() {}

  /**
   * Runs both fixed arms, retaining partial output on failure and refusing to overwrite evidence.
   *
   * @param args cached corpus, frozen sample JSON, new output JSONL
   * @throws IOException if evidence cannot be read or written
   */
  public static void main(String[] args) throws IOException {
    if (args.length != 3) throw new IllegalArgumentException("expected corpus, sample, output");
    String commit = System.getProperty("admission.commit", "");
    if (!commit.matches("[0-9a-f]{40}")) throw new IllegalArgumentException("source head required");
    byte[] corpus = Files.readAllBytes(Path.of(args[0]));
    if (!sha(corpus).equals(CORPUS_SHA))
      throw new IllegalArgumentException("corpus digest changed");
    byte[] sampleBytes = Files.readAllBytes(Path.of(args[1]));
    List<JsonNode> pairs = validatedPairs(JSON.readTree(corpus), JSON.readTree(sampleBytes));
    Path output = Path.of(args[2]);
    Files.createDirectories(output.toAbsolutePath().getParent());
    try (var writer =
        Files.newBufferedWriter(output, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW)) {
      line(
          writer,
          Map.of(
              "kind",
              "start",
              "source",
              commit,
              "corpusSha256",
              CORPUS_SHA,
              "sampleSha256",
              sha(sampleBytes),
              "model",
              MODEL,
              "pairs",
              pairs.size(),
              "java",
              System.getProperty("java.runtime.version"),
              "os",
              System.getProperty("os.name"),
              "arch",
              System.getProperty("os.arch"),
              "offline",
              true));
      var artifacts = new java.util.TreeMap<String, String>();
      for (String entry : System.getProperty("java.class.path").split(java.io.File.pathSeparator)) {
        Path file = Path.of(entry);
        if (Files.isRegularFile(file) && entry.endsWith(".jar")) {
          String name = file.getFileName().toString();
          String digest = sha(Files.readAllBytes(file));
          String previous = artifacts.putIfAbsent(name, digest);
          if (previous != null && !previous.equals(digest)) {
            throw new IllegalStateException("different runtime artifacts share a name: " + name);
          }
        }
      }
      line(writer, Map.of("kind", "runtime-artifacts", "sha256", artifacts));
      try (var runtime =
          ModelJars.openEmbeddingRuntime(
              ModelJar.of(MODEL), ModelLoadOptions.builder().offline(true).build())) {
        line(
            writer,
            Map.of(
                "kind",
                "model",
                "weightSha256",
                runtime.descriptor().sha256().orElseThrow(),
                "backend",
                runtime.model().getClass().getName()));
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MINUTES.toNanos(15);
        for (JsonNode pair : pairs) {
          if (System.nanoTime() > deadline)
            throw new IllegalStateException("evaluation budget exceeded");
          String incumbent = pair.path("incumbent").asText();
          String candidate = pair.path("claim").asText();
          float[] first = runtime.model().embed(incumbent);
          float[] second = runtime.model().embed(candidate);
          for (double threshold : new double[] {0.0, 0.85}) {
            var row = new LinkedHashMap<String, Object>();
            row.put("kind", "observation");
            row.put("id", pair.path("id").asText());
            row.put("source", pair.path("source").asText());
            row.put("contradiction", pair.path("labels").path("contradiction").asBoolean());
            row.put("incumbentSha256", sha(incumbent.getBytes(StandardCharsets.UTF_8)));
            row.put("claimSha256", sha(candidate.getBytes(StandardCharsets.UTF_8)));
            row.put("threshold", threshold);
            row.put("outcome", outcome(incumbent, candidate, first, second, threshold));
            line(writer, row);
          }
        }
        String first = "Jordan prefers email";
        String second = "Jordan prefers phone";
        float[] a = runtime.model().embed(first);
        float[] b = runtime.model().embed(second);
        for (double threshold : new double[] {0.0, 0.85}) {
          line(
              writer,
              Map.of(
                  "kind",
                  "synthetic-example",
                  "threshold",
                  threshold,
                  "outcome",
                  outcome(first, second, a, b, threshold)));
        }
        line(
            writer,
            Map.of("kind", "complete", "pairs", pairs.size(), "observations", pairs.size() * 2));
      }
    }
  }

  private static List<JsonNode> validatedPairs(JsonNode corpus, JsonNode sample) {
    if (!sample.isArray() || sample.size() != 128)
      throw new IllegalArgumentException("128 pairs required");
    var byId = new HashMap<String, JsonNode>();
    corpus.path("rows").forEach(row -> byId.put(row.path("id").asText(), row));
    var seen = new HashSet<String>();
    var strata = new HashMap<String, Integer>();
    var pairs = new ArrayList<JsonNode>();
    for (JsonNode selected : sample) {
      String id = selected.path("id").asText();
      JsonNode row = byId.get(id);
      if (row == null || !seen.add(id))
        throw new IllegalArgumentException("missing/duplicate pair: " + id);
      String source = row.path("source").asText();
      JsonNode label = row.path("labels").path("contradiction");
      if (!(source.equals("snli-test") || source.equals("mquake-cf-3k-v2"))
          || !row.path("split").asText().equals("heldout")
          || !label.isBoolean()
          || !selected.path("source").asText().equals(source)
          || !label.equals(selected.path("contradiction"))) {
        throw new IllegalArgumentException("invalid stratum: " + id);
      }
      for (String field : List.of("incumbent", "claim")) {
        String text = row.path(field).asText("");
        if (text.isBlank()
            || !sha(text.getBytes(StandardCharsets.UTF_8))
                .equals(selected.path(field + "_sha256").asText())) {
          throw new IllegalArgumentException("changed text: " + id);
        }
      }
      strata.merge(source + ":" + label.asBoolean(), 1, Integer::sum);
      pairs.add(row);
    }
    if (strata.size() != 4 || strata.values().stream().anyMatch(n -> n != 32)) {
      throw new IllegalArgumentException("each source/label stratum must have32 pairs");
    }
    return pairs;
  }

  private static String outcome(
      String incumbent, String candidate, float[] a, float[] b, double threshold) {
    var settings =
        AdmissionSettings.defaults()
            .withoutContradictionDetection()
            .withoutSemanticDedup()
            // The frozen 2026-12-27 comparison: one cut for both measures, 0 off.
            .withSemanticNearDuplicateRejection(
                threshold > 0.0, Math.max(threshold, 1e-9), threshold);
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
      if (store.get(SCOPE, "candidate").isPresent() != result.equals("admitted")) {
        throw new IllegalStateException("outcome does not match stored candidate");
      }
      return result;
    }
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
