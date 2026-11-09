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
import com.integrallis.memory.api.inference.FactExtractor;
import com.integrallis.memory.api.inference.FactExtractor.Fact;
import com.integrallis.memory.api.inference.PredicateResolver;
import com.integrallis.memory.api.inference.PredicateVocabulary;
import com.integrallis.memory.inference.LocalChatModel;
import com.integrallis.memory.inference.ModelRef;
import com.integrallis.memory.server.StageModels;
import com.integrallis.memory.server.extraction.LlmFactExtractor;
import com.integrallis.memory.server.extraction.LocalFactExtractor;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Does the supersession key hold still when the same relation is written more than one way?
 *
 * <p>Supersession requires exact equality of {@code (subject, predicate)}. If the extractor writes
 * {@code lives-in} on Monday and {@code residence} on Tuesday, the keys differ, the claims never
 * collide, and the store behaves like an accumulate-only one <i>while reporting that supersession
 * is enabled</i>. That is the worst failure available because it is silent, so the rate at which it
 * happens is a first-class number rather than a footnote.
 *
 * <h2>Why this is not a paraphrase test</h2>
 *
 * <p>The obvious design — write six relations, write five paraphrases of each, count how many
 * survive as one key — was rejected. Both halves would be authored here: the paraphrases and the
 * judgement of which names "mean the same relation". A corpus we wrote scores our own assumptions
 * back to us, and the labels would be the weakest part of the result while carrying all of its
 * weight.
 *
 * <p>This measures published text instead, and needs no labels at all. It runs the real extractor
 * over real haystack chunks and reports, per arm, how many <b>distinct keys</b> the same corpus
 * produces and how many keys attract <b>more than one claim</b>. The second number is the
 * operational one: a key with two or more claims is an adjudication opportunity, and a key with one
 * claim is a relation the store will never reason over. Fragmentation converts the former into the
 * latter, and that conversion is visible without anybody labelling anything.
 *
 * <h2>One extraction, three arms</h2>
 *
 * <p>The resolver runs <i>after</i> the model, so all three arms score the same raw extraction: one
 * LLM pass, three {@link PredicateResolver}s applied to its output. Arms therefore differ by the
 * resolver and by nothing else — no sampling noise between them, which a separate pass per arm
 * would have introduced and then hidden inside the effect.
 *
 * <p><b>This measures canonicalisation only, and says so.</b> The deployed vocabulary arm also
 * feeds known predicates into the extraction prompt, which changes what the model emits; that is a
 * second mechanism and is not measured here. This probe bounds what the post-hoc stage can do by
 * itself.
 *
 * <pre>
 *   ./gradlew :memory-bench:predicateStability \
 *       -Dmemory.bench.chunks=/path/to/chunks.json \
 *       [-Dmemory.bench.model=openai:gpt-4o-mini-2024-07-18]
 * </pre>
 *
 * <p>With no model named the probe runs the server's local fact extractor (#255); a hosted one is
 * an explicit {@code openai:} opt-in.
 *
 * <p>The chunks file is a JSON array of strings, written by the benchmark harness so that this
 * probe and the benchmark see byte-identical text.
 */
public final class PredicateStabilityProbe {

  private PredicateStabilityProbe() {}

  /** One arm: a named resolver and what it did to the corpus. */
  record Arm(String name, PredicateResolver resolver) {}

  record Tally(int claims, int distinctKeys, int keysWithConflict, int claimsOnConflictedKeys) {

    /** Claims sitting on a key no other claim shares — invisible to adjudication, by definition. */
    int orphanKeys() {
      return distinctKeys - keysWithConflict;
    }
  }

  /**
   * The extractor {@code memory.bench.model} names (#255): unset, the server's local default
   * ({@link StageModels#DEFAULT_FACTS}); a hosted one only as {@code openai:<id>}.
   *
   * @param configured the property's value, or {@code null} when unset
   */
  static ModelRef model(String configured) {
    return BenchModels.resolve(
        "memory.bench.model", configured, StageModels.DEFAULT_FACTS, Map.of());
  }

  private static void extractAll(FactExtractor extractor, List<String> chunks, List<Fact> raw) {
    for (var i = 0; i < chunks.size(); i++) {
      raw.addAll(extractor.extract(chunks.get(i)));
      System.out.printf("  chunk %d/%d — %d claims so far%n", i + 1, chunks.size(), raw.size());
    }
  }

  public static void main(String[] args) throws IOException {
    var chunkFile = System.getProperty("memory.bench.chunks");
    if (chunkFile == null || chunkFile.isBlank()) {
      throw new IllegalArgumentException(
          "-Dmemory.bench.chunks=<file> is required: a JSON array of chunk strings");
    }
    var model = model(System.getProperty("memory.bench.model"));

    var mapper = new ObjectMapper();
    List<String> chunks =
        mapper.readValue(
            Files.readString(Path.of(chunkFile)),
            mapper.getTypeFactory().constructCollectionType(List.class, String.class));

    System.out.printf(
        "predicate stability — %d chunks, model %s (%s)%n",
        chunks.size(), model.configured(), model.route());
    System.out.println(
        "one extraction pass; arms differ by resolver only, so no sampling noise between them");

    // A single pass. Every arm scores this same output.
    var raw = new ArrayList<Fact>();
    if (model.local()) {
      // The bound the server applies when unset (LocalContextBound, #201, models#357; S1 ran at
      // 8192). That class is a Spring post-processor this module cannot load, so the value is
      // repeated here; without it Qwen3.5's native context exceeds the heap (S1 amendment A6).
      var setByProbe = System.getProperty(LocalChatModel.MAX_CONTEXT_PROPERTY) == null;
      if (setByProbe) {
        System.setProperty(LocalChatModel.MAX_CONTEXT_PROPERTY, "8192");
      }
      System.out.println(
          "local context bound: "
              + System.getProperty(LocalChatModel.MAX_CONTEXT_PROPERTY)
              + (setByProbe ? " (set by the probe, the server's default)" : " (configured)"));
      try (var chat = LocalChatModel.open(model.configured())) {
        extractAll(new LocalFactExtractor(chat, PredicateResolver.passthrough(), 0), chunks, raw);
      }
    } else {
      extractAll(new LlmFactExtractor(model.id(), PredicateResolver.passthrough()), chunks, raw);
    }
    System.out.printf("%nextracted %d claims%n%n", raw.size());

    // The same vocabulary the server builds when no TSV is configured: whatever is on the
    // classpath. If that is empty the vocabulary arm is identical to the morphology arm, and the
    // table below will show it as such rather than implying a vocabulary was in play.
    var vocabulary = PredicateVocabulary.discover();
    var arms =
        List.of(
            new Arm("passthrough (no normalisation)", PredicateResolver.passthrough()),
            new Arm("morphology only (the default deployment)", PredicateResolver.morphologyOnly()),
            new Arm("morphology + declared vocabulary", PredicateResolver.using(vocabulary)));

    var results = new LinkedHashMap<String, Tally>();
    for (var arm : arms) {
      results.put(arm.name(), tally(raw, arm.resolver()));
    }

    System.out.printf("%-42s %8s %8s %8s %8s%n", "arm", "claims", "keys", "conflict", "orphan");
    for (var entry : results.entrySet()) {
      var t = entry.getValue();
      System.out.printf(
          "%-42s %8d %8d %8d %8d%n",
          entry.getKey(), t.claims(), t.distinctKeys(), t.keysWithConflict(), t.orphanKeys());
    }

    var base = results.get(arms.get(0).name());
    System.out.println();
    for (var arm : arms.subList(1, arms.size())) {
      var t = results.get(arm.name());
      System.out.printf(
          "%s: %+d distinct keys, %+d keys carrying a conflict (%.1f%% more adjudication "
              + "opportunities than no normalisation)%n",
          arm.name(),
          t.distinctKeys() - base.distinctKeys(),
          t.keysWithConflict() - base.keysWithConflict(),
          base.keysWithConflict() == 0
              ? Double.NaN
              : 100.0 * (t.keysWithConflict() - base.keysWithConflict()) / base.keysWithConflict());
    }

    // The relations the vocabulary does not cover are the honest other half of the result: a
    // vocabulary is a partial map, and the long-tail relations an enterprise cares about are the
    // least likely to be in it. Reported rather than left for a reviewer to ask about.
    var covered = 0;
    var uncovered = new TreeMap<String, Integer>();
    var morphology = PredicateResolver.morphologyOnly();
    var full = PredicateResolver.using(vocabulary);
    var seen = new HashSet<String>();
    for (var fact : raw) {
      var m = morphology.resolve(fact.predicate());
      if (!seen.add(m)) {
        continue;
      }
      if (full.resolve(fact.predicate()).equals(m)) {
        uncovered.merge(m, 1, Integer::sum);
      } else {
        covered++;
      }
    }
    System.out.printf(
        "%nvocabulary coverage: %d of %d distinct canonical relations are remapped by it; "
            + "%d pass through untouched%n",
        covered, seen.size(), uncovered.size());
    System.out.println(
        "untouched relations (a sample): " + uncovered.keySet().stream().limit(30).toList());
  }

  /** Group claims by {@code (subject, predicate)} under one resolver and count what collides. */
  private static Tally tally(List<Fact> facts, PredicateResolver resolver) {
    Map<String, List<Fact>> byKey = new HashMap<>();
    for (var fact : facts) {
      var key = fact.subject() + " " + resolver.resolve(fact.predicate());
      byKey.computeIfAbsent(key, k -> new ArrayList<>()).add(fact);
    }
    var conflicted = 0;
    var claimsOnConflicted = 0;
    for (var group : byKey.values()) {
      // A key attracts a conflict when two claims under it assert DIFFERENT objects. Two claims
      // with the same object are a restatement, not something to adjudicate, and counting them
      // would inflate every arm equally while meaning nothing.
      Set<String> objects = new HashSet<>();
      for (var fact : group) {
        objects.add(fact.object());
      }
      if (objects.size() > 1) {
        conflicted++;
        claimsOnConflicted += group.size();
      }
    }
    return new Tally(facts.size(), byKey.size(), conflicted, claimsOnConflicted);
  }
}
