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
import com.integrallis.memory.bench.dataset.DatasetSource;
import com.integrallis.memory.bench.dataset.EvalSet;
import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Creates fresh local vectors for the fixed #288 cohort, without retrieving or scoring. */
public final class MixedRetrievalInputs {
  private static final String MODEL = DatasetSweep.shortNames().get("gemma-300m");
  private static final String WEIGHTS =
      "b5ce9d77a3fc4b3b39ccb5643c36777911cc4eb46a66962eadfa3f5f60490d63";

  private MixedRetrievalInputs() {}

  /**
   * Creates a new cache and provenance record; existing evidence is never replaced.
   *
   * @param args new cache directory, new metadata path, cached weights path
   * @throws IOException if input preparation fails
   */
  public static void main(String[] args) throws IOException {
    if (args.length != 3)
      throw new IllegalArgumentException("expected cache dir, metadata, weights");
    var commit = System.getProperty("partition.commit", "");
    if (!commit.matches("[0-9a-f]{40}"))
      throw new IllegalArgumentException("source commit required");
    var directory = Path.of(args[0]);
    var metadataFile = Path.of(args[1]);
    var weights = Path.of(args[2]);
    if (Files.exists(directory) || Files.exists(metadataFile))
      throw new IllegalArgumentException("refusing to overwrite input evidence");
    if (!WEIGHTS.equals(MixedRetrievalSweep.sha(weights)))
      throw new IllegalArgumentException("cached model weights do not match the pinned artifact");
    var inputs = new TreeMap<String, List<EvalSet.Query>>();
    var datasets = new TreeMap<String, String>();
    for (var name : List.of("hotpotqa", "musique", "2wikimultihop")) {
      var file = DatasetSource.named(name).resolve();
      inputs.put(name, DatasetSweep.load(name, file, 200).queries());
      datasets.put(name, MixedRetrievalSweep.sha(file));
    }
    var corpus = MixedRetrievalSweep.prepare(inputs, 200);
    Files.createDirectory(directory);
    var cache = EmbeddingCache.fileFor(directory, MODEL, 768);
    var metadata = new LinkedHashMap<String, Object>();
    metadata.put("sourceCommit", commit);
    metadata.put("startedUtc", Instant.now().toString());
    metadata.put("model", MODEL);
    metadata.put("weightsSha256", WEIGHTS);
    metadata.put("datasets", datasets);
    metadata.put("dimension", 768);
    metadata.put("prefixes", "none");
    metadata.put(
        "runtimeArtifacts", MixedRetrievalSweep.runtimeArtifacts(Path.of("").toAbsolutePath()));
    try (var embedder = ParallelEmbedder.open(MODEL, 2)) {
      if (embedder.dimension() != 768) throw new IllegalArgumentException("wrong model dimension");
      write(corpus, cache, embedder, 768);
      metadata.put("workers", embedder.workerCount());
      metadata.put("truncatedInputs", embedder.truncatedCount());
    }
    MixedRetrievalSweep.validateVectors(corpus, EmbeddingCache.readRecords(cache), 768);
    metadata.put("cacheSha256", MixedRetrievalSweep.sha(cache));
    metadata.put("finishedUtc", Instant.now().toString());
    Files.writeString(
        metadataFile,
        new ObjectMapper().writerWithDefaultPrettyPrinter().writeValueAsString(metadata) + "\n",
        StandardOpenOption.CREATE_NEW);
  }

  static void write(MixedRetrievalSweep.Corpus corpus, Path cache, Embedder embedder, int dimension)
      throws IOException {
    var texts = new TreeMap<String, String>();
    for (var text : corpus.documents().values()) texts.put(EmbeddingCache.digest(text), text);
    for (var q : corpus.questions()) texts.put(EmbeddingCache.digest(q.text()), q.text());
    var entries = new ArrayList<>(texts.entrySet());
    try (var out =
        new DataOutputStream(
            new BufferedOutputStream(
                Files.newOutputStream(cache, StandardOpenOption.CREATE_NEW)))) {
      for (int from = 0; from < entries.size(); from += 32) {
        var batch = entries.subList(from, Math.min(entries.size(), from + 32));
        var vectors = embedder.embedAll(batch.stream().map(Map.Entry::getValue).toList());
        if (vectors.size() != batch.size()) throw new IllegalArgumentException("incomplete batch");
        for (int i = 0; i < batch.size(); i++) {
          var vector = vectors.get(i);
          if (vector.length != dimension) throw new IllegalArgumentException("wrong dimension");
          for (var value : vector) {
            if (!Float.isFinite(value)) throw new IllegalArgumentException("nonfinite embedding");
          }
          out.writeUTF(batch.get(i).getKey());
          out.writeInt(dimension);
          for (var value : vector) out.writeFloat(value);
        }
        out.flush();
        System.out.printf("Prepared %d/%d input vectors%n", from + batch.size(), entries.size());
      }
    }
  }
}
