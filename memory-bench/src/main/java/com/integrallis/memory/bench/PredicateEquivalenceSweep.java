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

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Does any cosine threshold separate relations that mean the same thing from relations that do not?
 *
 * <p>This is the gate on {@code docs/proposals/predicate-vocabulary.md} layer B, and it is written
 * to be able to <b>fail</b>. The proposal states in advance that if no threshold separates the two
 * classes cleanly, the equivalence layer does not ship: merging {@code founded-by} with {@code
 * founded-in} corrupts multi-hop chains far worse than a missed correction costs.
 *
 * <p>The predicates are real. Ninety-two distinct relations came out of a single FactConsolidation
 * sample on 2026-09-07 through our own extractor, which is the fragmentation the proposal is about.
 * The families are visible by eye — {@code location}/{@code located-in}/{@code located}, {@code
 * born-in}/{@code born}/{@code birthplace} — and so are the traps: {@code founded-by} against
 * {@code founded-in}, {@code city} against {@code continent} against {@code country}, {@code
 * chief-executive-officer} against {@code chairperson}.
 *
 * <p><b>The labels below are mine and are the weakest part of this measurement.</b> They are stated
 * as pairs rather than clusters so each judgement can be disputed individually, and the ambiguous
 * ones are deliberately left out of both sets rather than being assigned to whichever side would
 * flatter the result — {@code created} against {@code created-in}, {@code language} against {@code
 * official-language}, and {@code performed-by} against {@code performer} (an inverse, not a
 * synonym) are all excluded for that reason.
 *
 * <pre>
 *   ./gradlew :memory-bench:predicateSweep -Dmemory.bench.model=gemma-300m
 * </pre>
 */
public final class PredicateEquivalenceSweep {

  private static final String GEMMA =
      "org.modeljars.huggingface:ggml-org.embeddinggemma-300m-gguf.q8_0:3.0.0-q8_0.1";

  /** Pairs a correction must be able to cross: one relation, two names. */
  private static final String[][] MUST_MERGE = {
    {"location", "located-in"},
    {"location", "located"},
    {"located-in", "located"},
    {"born-in", "birthplace"},
    {"born", "birthplace"},
    {"born", "born-in"},
    {"died-in", "died"},
    {"died-in", "place-of-death"},
    {"died", "place-of-death"},
    {"spouse", "married"},
    {"employed-by", "employer"},
    {"employed", "employer"},
    {"employed", "employed-by"},
    {"worked-in", "works-in"},
    {"worked", "works"},
    {"worked-in", "worked"},
    {"educated", "educated-at"},
    {"developed-by", "developed"},
    {"citizen", "citizenship"},
    {"famous", "famous-for"},
  };

  /**
   * Pairs a correction must NOT cross: different relations that look or read alike.
   *
   * <p>{@code founded-by}/{@code founded-in} is the one this whole measurement turns on — E18
   * already records it as the reason {@link com.integrallis.memory.api.inference.PredicateCanon}
   * refuses to strip {@code -by} and {@code -in}.
   */
  private static final String[][] MUST_NOT_MERGE = {
    {"founded-by", "founded-in"},
    {"city", "country"},
    {"city", "continent"},
    {"country", "continent"},
    {"chief-executive-officer", "chairperson"},
    {"head-of-state", "head-of-government"},
    {"author", "director"},
    {"spouse", "child"},
    {"birthplace", "place-of-death"},
    {"employer", "employee"},
    {"language", "religion"},
    {"sport", "position"},
    {"founded-by", "developed-by"},
    {"educated-at", "worked-in"},
    {"performer", "author"},
  };

  private PredicateEquivalenceSweep() {}

  /**
   * The local embedder {@code memory.bench.model} names (#255); unset, EmbeddingGemma 300M.
   *
   * @param configured the property's value, or {@code null} when unset
   */
  static com.integrallis.memory.inference.ModelRef model(String configured) {
    return BenchModels.localOnly(
        BenchModels.resolve("memory.bench.model", configured, GEMMA, DatasetSweep.shortNames()));
  }

  public static void main(String[] args) {
    var model = model(System.getProperty("memory.bench.model")).id();
    var workers = Integer.getInteger("memory.bench.embedWorkers", 1);
    var templated = Boolean.getBoolean("memory.bench.templated");

    var vocabulary = new LinkedHashSet<String>();
    for (var pair : MUST_MERGE) {
      vocabulary.add(pair[0]);
      vocabulary.add(pair[1]);
    }
    for (var pair : MUST_NOT_MERGE) {
      vocabulary.add(pair[0]);
      vocabulary.add(pair[1]);
    }
    var terms = List.copyOf(vocabulary);

    CloseableEmbedder embedder;
    try {
      embedder = ParallelEmbedder.open(model, workers);
    } catch (RuntimeException e) {
      System.out.println("Embedding model unavailable, nothing to measure: " + e.getMessage());
      return;
    }

    try (embedder) {
      // A bare predicate is one or two words and an embedder has little to work with. The
      // templated form gives it a sentence shape instead, and whether that helps is itself a
      // measurement rather than an assumption -- so both are runnable and neither is the default.
      var texts =
          terms.stream()
              .map(t -> templated ? "the " + t.replace('-', ' ') + " of something" : t)
              .toList();
      var vectors = embedder.embedAll(texts);
      System.out.printf(
          "%d relations, %d-d embedder, %s form%n%n",
          terms.size(), embedder.dimension(), templated ? "templated" : "bare");

      System.out.printf(
          "  %9s%9s%9s%9s%9s   %s%n",
          "threshold", "caught", "missed", "bad", "precision", "verdict");
      for (var threshold = 0.60; threshold <= 0.96; threshold += 0.02) {
        var caught = 0;
        for (var pair : MUST_MERGE) {
          if (cosine(vectorFor(terms, vectors, pair[0]), vectorFor(terms, vectors, pair[1]))
              >= threshold) {
            caught++;
          }
        }
        var bad = 0;
        for (var pair : MUST_NOT_MERGE) {
          if (cosine(vectorFor(terms, vectors, pair[0]), vectorFor(terms, vectors, pair[1]))
              >= threshold) {
            bad++;
          }
        }
        var precision = caught + bad == 0 ? 1.0 : (double) caught / (caught + bad);
        var verdict = bad == 0 ? (caught > 0 ? "CLEAN" : "useless — catches nothing") : "";
        System.out.printf(
            "  %9.2f%9d%9d%9d%9.3f   %s%n",
            threshold, caught, MUST_MERGE.length - caught, bad, precision, verdict);
      }

      System.out.println("\n  the pairs, by similarity — read these, the table hides which ones:");
      var rows = new ArrayList<String>();
      for (var pair : MUST_MERGE) {
        rows.add(
            String.format(
                "    %.3f  SAME  %s / %s",
                cosine(vectorFor(terms, vectors, pair[0]), vectorFor(terms, vectors, pair[1])),
                pair[0],
                pair[1]));
      }
      for (var pair : MUST_NOT_MERGE) {
        rows.add(
            String.format(
                "    %.3f  DIFF  %s / %s",
                cosine(vectorFor(terms, vectors, pair[0]), vectorFor(terms, vectors, pair[1])),
                pair[0],
                pair[1]));
      }
      rows.sort((a, b) -> b.compareTo(a));
      rows.forEach(System.out::println);

      System.out.println(
          "\n  A threshold ships only if some row reads CLEAN with a useful catch count.");
      System.out.println(
          "  Overlap between the highest DIFF and the lowest SAME is the whole question.");
    }
  }

  private static float[] vectorFor(List<String> terms, List<float[]> vectors, String term) {
    var index = terms.indexOf(term.toLowerCase(Locale.ROOT));
    if (index < 0) {
      throw new IllegalStateException("term not embedded: " + term);
    }
    return vectors.get(index);
  }

  private static double cosine(float[] a, float[] b) {
    var dot = 0.0;
    var na = 0.0;
    var nb = 0.0;
    for (var i = 0; i < a.length && i < b.length; i++) {
      dot += (double) a[i] * b[i];
      na += (double) a[i] * a[i];
      nb += (double) b[i] * b[i];
    }
    return na == 0.0 || nb == 0.0 ? 0.0 : dot / (Math.sqrt(na) * Math.sqrt(nb));
  }

  /** Unused today; kept so a caller can ask for the full set rather than the labelled pairs. */
  static Set<String> labelledTerms() {
    var all = new LinkedHashSet<String>();
    for (var pair : MUST_MERGE) {
      all.add(pair[0]);
      all.add(pair[1]);
    }
    for (var pair : MUST_NOT_MERGE) {
      all.add(pair[0]);
      all.add(pair[1]);
    }
    return all;
  }
}
