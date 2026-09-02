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

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.api.text.Tokenizer;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.inference.ModelJarsEmbedder;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Measures retrieval quality with one technique varied at a time, so a number can be attributed to
 * a stage rather than to the pipeline as a whole.
 *
 * <p>Reports three numbers per configuration. <b>Recall@k</b> is how much of what should have been
 * found was found. <b>MRR</b> is how near the top the first correct memory landed, which recall
 * ignores. <b>False answers</b> counts queries that should have returned nothing but returned
 * something — the failure mode recall cannot see, and the one a similarity floor is supposed to
 * prevent.
 *
 * <p>Run with {@code ./gradlew :memory-bench:run}, optionally naming which comparisons to run:
 * {@code --args="retrievers floor"}. With no arguments every group runs. Add {@code
 * -Dmemory.bench.stopwords=true} to drop function words before lexical matching.
 *
 * <p>Requires the embedding model; without it there is nothing to measure and the run says so
 * rather than inventing numbers.
 */
public final class RetrievalSweep {

  private static final String MODEL =
      "org.modeljars.huggingface:second-state.all-minilm-l6-v2-embedding-gguf.q4_k_m:2.0.0-q4_k_m.1";
  private static final MemoryScope SCOPE = MemoryScope.of("bench", "subject");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant NOW = Instant.parse("2026-03-02T00:00:00Z");
  private static final int K = 3;

  private RetrievalSweep() {}

  public static void main(String[] args) {
    Map<String, List<Ablations.Case>> groups;
    try {
      groups = Ablations.select(args);
    } catch (IllegalArgumentException e) {
      System.out.println(e.getMessage());
      return;
    }

    var dropFunctionWords = Boolean.getBoolean("memory.bench.stopwords");
    // Recall records that a memory was read, so within one store earlier queries make the memories
    // they touched look fresher to later ones — measuring the corpus's arbitrary query order rather
    // than retrieval quality. Each query therefore gets a fresh store unless accumulation is asked
    // for, which is itself worth measuring but is a different question.
    var accumulate = Boolean.getBoolean("memory.bench.accumulate");

    ModelJarsEmbedder embedder;
    try {
      embedder = ModelJarsEmbedder.open(MODEL);
    } catch (RuntimeException e) {
      System.out.println("Embedding model unavailable, nothing to measure: " + e.getMessage());
      return;
    }

    try (embedder) {
      System.out.printf(
          "Retrieval ablations — %d memories, %d queries, k=%d, model %d-d, stop-words %s%n",
          LabelledCorpus.MEMORIES.size(),
          LabelledCorpus.QUERIES.size(),
          K,
          embedder.dimension(),
          dropFunctionWords ? "removed" : "kept");
      System.out.printf(
          "Access history %s across queries%n",
          accumulate ? "accumulates" : "reset per query (order-independent)");

      // Embedding is the expensive part and does not depend on any knob, so it is done once and
      // reused across every configuration; otherwise the sweep would spend all its time re-encoding
      // identical text.
      var embeddings = new LinkedHashMap<String, float[]>();
      LabelledCorpus.MEMORIES.forEach((id, text) -> embeddings.put(id, embedder.embed(text)));
      var queryEmbeddings = new LinkedHashMap<String, float[]>();
      LabelledCorpus.QUERIES.forEach(
          query -> queryEmbeddings.put(query.text(), embedder.embed(query.text())));

      groups.forEach(
          (name, cases) -> {
            System.out.printf("%n%s%n", name);
            System.out.println(
                "  configuration          recall@k      MRR   false answers   settings");
            for (var ablation : cases) {
              var result =
                  evaluate(
                      embedder.dimension(),
                      embeddings,
                      queryEmbeddings,
                      ablation.settings(),
                      dropFunctionWords,
                      accumulate);
              System.out.printf(
                  "  %-20s     %6.3f   %6.3f   %d of %-11d %s%n",
                  ablation.name(),
                  result.recall(),
                  result.mrr(),
                  result.falseAnswers(),
                  result.shouldBeEmpty(),
                  ablation.settings().describe());
            }
          });

      System.out.println();
      System.out.println(
          "Recall counts only queries with a right answer; false answers counts the rest.");
    }
  }

  private record Result(double recall, double mrr, int falseAnswers, int shouldBeEmpty) {}

  /** Builds a store at these settings and scores every labelled query against it. */
  private static Result evaluate(
      int dimension,
      Map<String, float[]> embeddings,
      Map<String, float[]> queryEmbeddings,
      RetrievalSettings settings,
      boolean dropFunctionWords,
      boolean accumulate) {
    java.util.function.Supplier<MemoryStore> build =
        () -> {
          var store =
              new MemoryStore(
                  new InMemoryDocumentStore(),
                  new BruteForceVectorIndex(dimension),
                  dropFunctionWords
                      ? new Bm25TextIndex(
                          text -> withoutFunctionWords(Tokenizer.standard().tokenize(text)))
                      : new Bm25TextIndex(),
                  settings);
          LabelledCorpus.MEMORIES.forEach(
              (id, text) ->
                  store.remember(
                      MemoryRecord.create(id, SCOPE, MemoryType.SEMANTIC, text, Map.of(), T0),
                      embeddings.get(id)));
          return store;
        };

    try (var shared = build.get()) {
      var recallSum = 0.0;
      var reciprocalRankSum = 0.0;
      var scored = 0;
      var falseAnswers = 0;
      var shouldBeEmpty = 0;

      for (var query : LabelledCorpus.QUERIES) {
        var perQuery = accumulate ? null : build.get();
        var store = accumulate ? shared : perQuery;
        var returned =
            store
                .recall(
                    SCOPE,
                    query.text(),
                    queryEmbeddings.get(query.text()),
                    K,
                    MemoryFilter.any(),
                    NOW)
                .stream()
                .map(MemoryRecord::id)
                .toList();
        if (perQuery != null) {
          perQuery.close();
        }

        if (query.relevant().isEmpty()) {
          shouldBeEmpty++;
          if (!returned.isEmpty()) {
            falseAnswers++;
          }
          continue;
        }
        scored++;
        var found = returned.stream().filter(query.relevant()::contains).count();
        recallSum += (double) found / query.relevant().size();
        reciprocalRankSum += reciprocalRank(returned, query);
      }
      return new Result(
          scored == 0 ? 0 : recallSum / scored,
          scored == 0 ? 0 : reciprocalRankSum / scored,
          falseAnswers,
          shouldBeEmpty);
    }
  }

  /** One over the position of the first correct memory, or zero if none was returned. */
  private static double reciprocalRank(List<String> returned, LabelledCorpus.Query query) {
    for (var i = 0; i < returned.size(); i++) {
      if (query.relevant().contains(returned.get(i))) {
        return 1.0 / (i + 1);
      }
    }
    return 0.0;
  }

  /**
   * The commonest English function words. Present only to test whether they are what lets an
   * unrelated query match; a real stop-word list belongs in a tokenizer, not here.
   */
  private static final Set<String> FUNCTION_WORDS =
      Set.of(
          "a", "an", "the", "of", "to", "in", "on", "at", "for", "and", "or", "is", "are", "was",
          "were", "be", "by", "with", "from", "as", "that", "this", "it", "its", "how", "what",
          "when", "where", "who", "do", "does", "did", "my", "i");

  private static List<String> withoutFunctionWords(List<String> terms) {
    return terms.stream().filter(term -> !FUNCTION_WORDS.contains(term)).toList();
  }
}
