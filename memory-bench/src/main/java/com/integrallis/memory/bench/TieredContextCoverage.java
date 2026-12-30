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
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.packing.ContextTiers;
import com.integrallis.memory.api.packing.PackingStrategy;
import com.integrallis.memory.api.packing.StoredContextSummary;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.text.CharactersPerTokenEstimator;
import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.inference.ModelTokenizer;
import com.integrallis.memory.mcp.MemoryTools;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.ToIntFunction;

/** Native-session tier ablations through the shipping facade and real expansion tool. */
public final class TieredContextCoverage {
  static final String TOKENIZER =
      "org.modeljars.huggingface:ggml-org.qwen3-0.6b-gguf.q4_0:3.0.0-q4_0.1";
  private static final Embedder UNUSED =
      new Embedder() {
        public int dimension() {
          return 2;
        }

        public float[] embed(String text) {
          return new float[] {1, 0};
        }
      };
  private static final CharactersPerTokenEstimator ESTIMATOR = new CharactersPerTokenEstimator();

  private TieredContextCoverage() {}

  static String hash(String value) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    } catch (java.security.NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
  }

  record Arm(String name, int budget, Memory memory, MemoryTools tools) implements AutoCloseable {
    public void close() {
      memory.close();
    }
  }

  static List<String> expansionIds(
      com.integrallis.memory.api.packing.TieredContext context, boolean enabled) {
    return enabled
        ? context.entries().stream()
            .filter(e -> !e.tier().equals("full"))
            .limit(3)
            .map(e -> e.id())
            .toList()
        : List.of();
  }

  static List<Arm> arms(JsonNode unit, MemoryScope scope, Clock clock) {
    var arms = new ArrayList<Arm>();
    try {
      for (int budget : new int[] {512, 2048}) {
        for (int level = 0; level < 3; level++) {
          for (boolean expand : new boolean[] {false, true}) {
            String name =
                List.of("full", "summary", "pointer").get(level) + (expand ? "+expand" : "");
            var memory =
                Memory.builder()
                    .embedder(UNUSED)
                    .clock(clock)
                    .retrieval(RetrievalSettings.defaults().lexicalOnly().withoutRecency())
                    .contextPacking(PackingStrategy.GREEDY, budget)
                    .contextTiers(new ContextTiers(true, level >= 1, level >= 2, expand))
                    .build();
            var arm =
                new Arm(
                    name,
                    budget,
                    memory,
                    new MemoryTools(memory, scope.tenantId(), clock).withoutReadWriteBack());
            arms.add(arm);
            for (var r : unit.path("records")) {
              var metadata = new HashMap<String, String>();
              metadata.put("authority", "IMPORT");
              if (!r.path("summary").asText().isBlank()) {
                metadata.putAll(
                    new StoredContextSummary(
                            r.path("summary").asText(),
                            r.path("sourceHash").asText(),
                            r.path("model").asText(),
                            r.path("prompt").asText())
                        .metadata());
              }
              memory
                  .engine()
                  .remember(
                      MemoryRecord.create(
                          r.path("id").asText(),
                          scope,
                          "episodic",
                          r.path("text").asText(),
                          metadata,
                          Instant.parse(r.path("at").asText())),
                      new float[] {1, 0});
            }
          }
        }
      }
      return arms;
    } catch (RuntimeException | Error failure) {
      arms.forEach(Arm::close);
      throw failure;
    }
  }

  static Map<String, Object> observation(
      Arm arm,
      MemoryScope scope,
      Principal who,
      List<MemoryRecord> ranked,
      ToIntFunction<String> actualTokens) {
    var issued = arm.memory().tieredContext(who, scope, ranked, Set.of());
    var context = issued.context();
    var expansions = new ArrayList<Map<String, Object>>();
    int expansionTokens = 0;
    int expansionEstimated = 0;
    var expand = arm.tools().tool("memory_expand").orElseThrow();
    for (var id : expansionIds(context, arm.memory().contextTiers().expand())) {
      var full = arm.memory().expandContext(who, scope, issued.windowId(), id).orElseThrow();
      var response =
          expand.call(
              Map.of("userId", scope.scopeId(), "windowId", issued.windowId(), "memoryId", id));
      var expected = "[episodic] " + full.content() + "\nrecorded " + full.validity().recordedAt();
      if (!response.equals(expected))
        throw new IllegalStateException("expansion response differs from current source");
      int actual = actualTokens.applyAsInt(response);
      int estimated = ESTIMATOR.estimateTokens(response);
      expansionTokens += actual;
      expansionEstimated += estimated;
      expansions.add(
          Map.of(
              "id",
              id,
              "textSha256",
              hash(response),
              "characters",
              response.length(),
              "estimatedTokens",
              estimated,
              "actualTokens",
              actual,
              "sourceHash",
              StoredContextSummary.sourceHash(full.content())));
    }
    var result = new LinkedHashMap<String, Object>();
    result.put("arm", arm.name());
    result.put("budget", arm.budget());
    result.put("windowId", issued.windowId());
    result.put("entries", context.entries());
    result.put("dropped", context.dropped());
    result.put("textSha256", hash(context.text()));
    result.put("characters", context.text().length());
    result.put("estimatedTokens", context.tokensUsed());
    result.put("actualTokens", actualTokens.applyAsInt(context.text()));
    result.put("expansions", expansions);
    result.put("expansionTokens", expansionTokens);
    result.put("expansionEstimatedTokens", expansionEstimated);
    if (context.tokensUsed() != ESTIMATOR.estimateTokens(context.text())
        || context.tokensUsed() > arm.budget())
      throw new IllegalStateException("initial estimator budget violated");
    return result;
  }

  public static void main(String[] args) throws Exception {
    if (args.length != 2)
      throw new IllegalArgumentException("prepared native input and new output required");
    var out = Path.of(args[1]);
    Files.createDirectory(out);
    var json = new ObjectMapper();
    var tokenizer = ModelTokenizer.open(TOKENIZER);
    var metadata = new LinkedHashMap<String, Object>();
    metadata.put("startedAt", Instant.now().toString());
    metadata.put("tokenizer", TOKENIZER);
    metadata.put("inputSha256", hash(Files.readString(Path.of(args[0]))));
    metadata.put("java", System.getProperty("java.runtime.version"));
    metadata.put("maxHeapBytes", Runtime.getRuntime().maxMemory());
    metadata.put("estimator", "ceil(UTF-16-code-units/4)");
    json.writerWithDefaultPrettyPrinter().writeValue(out.resolve("run.json").toFile(), metadata);
    int completed = 0;
    try (var input = Files.newBufferedReader(Path.of(args[0]))) {
      String line;
      while ((line = input.readLine()) != null) {
        var unit = json.readTree(line);
        var scope =
            MemoryScope.of(
                "tier-bench", unit.path("dataset").asText() + "-" + unit.path("unitId").asText());
        var who = Principal.user(scope.scopeId(), scope.tenantId());
        var clock =
            Clock.fixed(
                Instant.parse(unit.path("questions").get(0).path("at").asText()), ZoneOffset.UTC);
        var arms = arms(unit, scope, clock);
        var costs = new HashMap<String, Integer>();
        ToIntFunction<String> actualTokens =
            text -> costs.computeIfAbsent(text, tokenizer::applyAsInt);
        try {
          for (var question : unit.path("questions")) {
            var ranked =
                arms.getFirst()
                    .memory()
                    .recall(
                        who, scope, question.path("text").asText(), 100, MemoryFilter.any(), false);
            var observations = new ArrayList<Map<String, Object>>();
            for (var arm : arms)
              observations.add(observation(arm, scope, who, ranked, actualTokens));
            var row = new LinkedHashMap<String, Object>();
            row.put("dataset", unit.path("dataset").asText());
            row.put("unitId", unit.path("unitId").asText());
            row.put("questionId", question.path("id").asText());
            row.put("ranked", ranked.stream().map(MemoryRecord::id).toList());
            row.put("outcomes", observations);
            Files.writeString(
                out.resolve("cases.jsonl"),
                json.writeValueAsString(row) + "\n",
                StandardOpenOption.CREATE,
                StandardOpenOption.APPEND);
            completed++;
          }
        } finally {
          arms.forEach(Arm::close);
        }
        System.out.println("completed " + completed + "/1654");
      }
    }
    metadata.put("completedCases", completed);
    metadata.put("finishedAt", Instant.now().toString());
    metadata.put("casesSha256", hash(Files.readString(out.resolve("cases.jsonl"))));
    json.writerWithDefaultPrettyPrinter().writeValue(out.resolve("run.json").toFile(), metadata);
  }
}
