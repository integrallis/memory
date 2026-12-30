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
import com.integrallis.memory.api.packing.BudgetSlices;
import com.integrallis.memory.api.packing.PackedContext;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.text.TokenEstimator;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.core.inference.HeuristicIntentClassifier;
import com.integrallis.memory.core.packing.ContextAssembler;
import com.integrallis.memory.inference.ModelTokenizer;
import com.integrallis.memory.security.SecuredMemoryStore;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Matched-candidate, matched-total-text-budget packing comparison on native public corpora. */
public final class ContextSliceCoverage {
  private static final String TOKENIZER =
      "org.modeljars.huggingface:ggml-org.qwen3-0.6b-gguf.q4_0:3.0.0-q4_0.1";

  private ContextSliceCoverage() {}

  record Baseline(PackedContext context, int contextCeiling) {}

  /** Preserve the baseline packer while reserving the same untruncated question text. */
  static Baseline baseline(
      List<MemoryRecord> ranked, String query, int budget, TokenEstimator tokens) {
    int fixed = tokens.estimateTokens(query);
    if (fixed > budget) throw new IllegalArgumentException("fixed query exceeds budget");
    int remaining = budget - fixed - (query.isEmpty() ? 0 : tokens.estimateTokens("\n\n"));
    while (remaining > 0) {
      var packed =
          ContextAssembler.builder()
              .budgetTokens(remaining)
              .estimator(tokens)
              .build()
              .assemble(ranked, "");
      if (tokens.estimateTokens(combined(query, packed.text())) <= budget)
        return new Baseline(packed, remaining);
      remaining--;
    }
    return new Baseline(
        new PackedContext(
            "", com.integrallis.memory.api.packing.PackingStrategy.GREEDY, 0, 0, List.of(), ranked),
        0);
  }

  static String combined(String query, String context) {
    return context.isEmpty() ? query : query.isEmpty() ? context : query + "\n\n" + context;
  }

  /** Run a fresh replica; prepared content and outcomes stay in external output directories. */
  public static void main(String[] args) throws Exception {
    if (args.length != 3)
      throw new IllegalArgumentException("expected prepared inputs, new output, policies");
    var out = Path.of(args[1]);
    Files.createDirectory(out);
    var json = new ObjectMapper();
    var tokenizer = ModelTokenizer.open(TOKENIZER);
    // Cache only exact tokenizer calls; no approximation or cross-model reuse.
    var costs = new java.util.HashMap<String, Integer>();
    TokenEstimator tokens = text -> costs.computeIfAbsent(text, tokenizer::applyAsInt);
    var policies = new LinkedHashMap<String, BudgetSlices>();
    for (var name : List.of("equal", "intent", "intent-reversed", "facts-only", "history-only")) {
      try (var reader = Files.newBufferedReader(Path.of(args[2]).resolve(name + ".properties"))) {
        policies.put(name, BudgetSlices.read(reader));
      }
    }
    var settings = RetrievalSettings.defaults().lexicalOnly().withoutRecency();
    var metadata = new LinkedHashMap<String, Object>();
    metadata.put("startedAt", Instant.now().toString());
    metadata.put("tokenizer", TOKENIZER);
    metadata.put("retrieval", settings.describe());
    metadata.put("java", System.getProperty("java.runtime.version"));
    metadata.put("maxHeapBytes", Runtime.getRuntime().maxMemory());
    metadata.put("inputSha256", hash(Files.readString(Path.of(args[0]))));
    json.writerWithDefaultPrettyPrinter().writeValue(out.resolve("run.json").toFile(), metadata);
    int completed = 0;
    try (var input = Files.newBufferedReader(Path.of(args[0]))) {
      String line;
      while ((line = input.readLine()) != null) {
        var unit = json.readTree(line);
        var scope =
            MemoryScope.of(
                "slice-bench", unit.path("dataset").asText() + "-" + unit.path("unitId").asText());
        var who = Principal.user(scope.scopeId(), scope.tenantId());
        try (var engine =
            new MemoryStore(
                new InMemoryDocumentStore(),
                new BruteForceVectorIndex(2),
                new Bm25TextIndex(),
                settings)) {
          for (var r : unit.path("records")) {
            engine.remember(
                MemoryRecord.create(
                    r.path("id").asText(),
                    scope,
                    r.path("type").asText(),
                    r.path("text").asText(),
                    Map.of("authority", "IMPORT"),
                    Instant.parse(r.path("at").asText())),
                new float[] {1, 0});
          }
          var secured = SecuredMemoryStore.withDefaults(engine);
          for (var q : unit.path("questions")) {
            var query = q.path("text").asText();
            var ranked =
                secured.recall(
                    who,
                    scope,
                    query,
                    new float[] {1, 0},
                    100,
                    MemoryFilter.any(),
                    Instant.parse(q.path("at").asText()),
                    false);
            var intent = new HeuristicIntentClassifier().classify(query);
            var outcomes = new ArrayList<Map<String, Object>>();
            for (int budget : new int[] {512, 2048}) {
              var base = baseline(ranked, query, budget, tokens);
              outcomes.add(
                  outcome(
                      "baseline", budget, base.contextCeiling(), base.context(), query, tokens));
              for (var policy : policies.entrySet()) {
                var packed =
                    ContextAssembler.builder()
                        .budgetTokens(budget)
                        .estimator(tokens)
                        .slices(policy.getValue())
                        .build()
                        .assemble(ranked, "", intent, query);
                outcomes.add(
                    outcome(
                        policy.getKey(),
                        budget,
                        Math.max(
                            0,
                            budget - tokens.estimateTokens(query) - tokens.estimateTokens("\n\n")),
                        packed,
                        query,
                        tokens));
              }
            }
            var row = new LinkedHashMap<String, Object>();
            row.put("dataset", unit.path("dataset").asText());
            row.put("unitId", unit.path("unitId").asText());
            row.put("questionId", q.path("id").asText());
            row.put("intent", intent.name());
            row.put("ranked", ranked.stream().map(MemoryRecord::id).toList());
            row.put("outcomes", outcomes);
            Files.writeString(
                out.resolve("cases.jsonl"),
                json.writeValueAsString(row) + "\n",
                StandardOpenOption.CREATE,
                StandardOpenOption.APPEND);
            completed++;
          }
        }
        costs.clear();
        System.out.println("completed " + completed + "/1654");
      }
    }
    if (completed != 1654) throw new IllegalStateException("native population incomplete");
    metadata.put("completedCases", completed);
    metadata.put("finishedAt", Instant.now().toString());
    metadata.put("casesSha256", hash(Files.readString(out.resolve("cases.jsonl"))));
    json.writerWithDefaultPrettyPrinter().writeValue(out.resolve("run.json").toFile(), metadata);
  }

  static String hash(String text) {
    try {
      return java.util.HexFormat.of()
          .formatHex(
              java.security.MessageDigest.getInstance("SHA-256")
                  .digest(text.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    } catch (java.security.NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
  }

  private static Map<String, Object> outcome(
      String arm,
      int budget,
      int contextCeiling,
      PackedContext packed,
      String query,
      TokenEstimator tokens) {
    var full = tokens.estimateTokens(combined(query, packed.text()));
    if (full > budget || tokens.estimateTokens(packed.text()) != packed.tokensUsed())
      throw new IllegalStateException("rendered budget invariant");
    var row = new LinkedHashMap<String, Object>();
    row.put("arm", arm);
    row.put("budget", budget);
    row.put("contextCeiling", contextCeiling);
    row.put("contextTokens", packed.tokensUsed());
    row.put("totalTokens", full);
    row.put("included", packed.included().stream().map(MemoryRecord::id).toList());
    row.put("dropped", packed.dropped().stream().map(MemoryRecord::id).toList());
    row.put("textSha256", hash(packed.text()));
    row.put("allocation", packed.allocation().orElse(null));
    return row;
  }
}
