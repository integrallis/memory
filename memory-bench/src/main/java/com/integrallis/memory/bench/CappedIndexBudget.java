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

import com.integrallis.memory.api.admission.AdmissionJournal;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.core.projection.Projection;
import com.integrallis.memory.core.projection.ProjectionPolicy;
import com.integrallis.memory.inference.LocalChatModel;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Collectors;

/** #135: fixed entry caps against explicit reader budgets; no generation or retrieval scoring. */
public final class CappedIndexBudget {
  private static final int SIZE = 10_000;

  private CappedIndexBudget() {}

  /**
   * Runs the frozen reader-budget arms.
   *
   * @param args a new output directory, the pinned LongMemEval-S file, tokenizer model id, and
   *     optional "exact" enforcement
   * @throws Exception if an input, model, corpus, or output operation fails
   */
  public static void main(String[] args) throws Exception {
    if (args.length != 3 && (args.length != 4 || !args[3].equals("exact")))
      throw new IllegalArgumentException("expected output, dataset, tokenizer, optional exact");
    boolean exact = args.length == 4;
    var exactCounter =
        exact
            ? com.integrallis.memory.inference.ModelTokenizer.open(
                args[2].replaceFirst("^modeljars:", ""))
            : null;
    var out = Path.of(args[0]);
    if (Files.exists(out)) {
      throw new IllegalArgumentException("output must be a new directory");
    }
    Files.createDirectories(out);
    var turns = ProjectionRenderSweep.turns(Path.of(args[1]), SIZE);
    var corpus = MessageDigest.getInstance("SHA-256");
    for (var turn : turns) {
      corpus.update(
          (turn.id() + "\0" + turn.content() + "\0" + turn.at() + "\n")
              .getBytes(StandardCharsets.UTF_8));
    }
    var corpusHash = HexFormat.of().formatHex(corpus.digest());
    var scope = MemoryScope.of("bench", "longmemeval-s");
    try (var tokenizer =
            LocalChatModel.open(args[2], 1, org.modeljars.ModelLoadOptions.UNBOUNDED_CONTEXT);
        var store =
            new MemoryStore(
                new InMemoryDocumentStore(),
                new BruteForceVectorIndex(1),
                null,
                RetrievalSettings.defaults().semanticOnly())) {
      store.admissionJournal(AdmissionJournal.inMemory(new ArrayList<>()));
      for (var turn : turns) {
        store.remember(
            MemoryRecord.create(
                turn.id(),
                scope,
                MemoryType.EPISODIC,
                turn.content(),
                Map.of("authority", "IMPORT"),
                turn.at()),
            new float[] {1});
      }
      var records = store.records(scope);
      if (records.size() != SIZE) {
        throw new IllegalStateException("admitted corpus differs from protocol");
      }
      var files =
          records.stream()
              .map(r -> Projection.fileStem(r.id()) + ".md")
              .sorted()
              .collect(Collectors.joining("\n", "", "\n"));
      Files.writeString(out.resolve("records.txt"), files);
      for (var context : new int[] {0, 40_000, 128_000}) {
        var budget = context / 10;
        // The exact rational form of floor(budget / 66.4), frozen before measurement.
        var cap = budget * 10 / 664;
        var arm = context == 0 ? "unlimited" : "context-" + context;
        var directory = Files.createDirectory(out.resolve(arm));
        var policy = cap == 0 ? ProjectionPolicy.unlimited() : ProjectionPolicy.capped(cap);
        if (exact && cap > 0)
          policy =
              new ProjectionPolicy(
                  cap,
                  policy.selector(),
                  java.util.Optional.of(
                      new ProjectionPolicy.TokenBudget(budget, args[2], exactCounter)));
        var tree =
            Projection.renderTree(
                records, store.journalEntries(scope), policy, store.constructionOf(scope));
        for (var record : records) {
          if (!tree.containsKey(Projection.fileStem(record.id()) + ".md")) {
            throw new IllegalStateException("projection lost a record file");
          }
        }
        for (var entry : tree.entrySet()) {
          if (entry.getKey().equals("MEMORY.md")
              || entry.getKey().equals("index.md")
              || entry.getKey().matches("MORE-\\d+\\.md")) {
            Files.writeString(directory.resolve(entry.getKey()), entry.getValue());
          }
        }
        var index = tree.get("MEMORY.md");
        var result = new LinkedHashMap<String, Object>();
        result.put("arm", arm);
        if (exact) result.put("tokenBudgetEnforced", cap > 0);
        result.put("entries", SIZE);
        result.put("readerContextTokens", context);
        result.put("indexBudgetTokens", budget);
        result.put("maxEntries", cap);
        result.put("selector", cap == 0 ? "BY_ID" : "MOST_RECENT");
        result.put("corpusSha256", corpusHash);
        result.put("recordFilesSha256", hash(files));
        result.put("indexSha256", hash(index));
        result.put("lines", index.lines().count());
        result.put("bytes", index.getBytes(StandardCharsets.UTF_8).length);
        result.put("tokens", tokenizer.tokenCount(index));
        result.put("tokenizer", tokenizer.id());
        result.put("tokenizerRoute", tokenizer.route());
        result.put("artifactSha256", tokenizer.provenance().artifactSha256());
        result.put("maxHeapBytes", Runtime.getRuntime().maxMemory());
        result.put("jvm", System.getProperty("java.runtime.version"));
        result.put("finishedAt", java.time.Instant.now().toString());
        var json = ProjectionRenderSweep.json(result) + "\n";
        Files.writeString(directory.resolve("result.json"), json);
        System.out.print(json);
      }
    }
  }

  private static String hash(String text) throws Exception {
    return HexFormat.of()
        .formatHex(
            MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
  }
}
