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

/**
 * Measures retrieval quality across a range of similarity floors, so the floor can be chosen from
 * evidence rather than from geometry.
 *
 * <p>Reports three numbers per setting. <b>Recall@k</b> is how much of what should have been found
 * was found. <b>MRR</b> is how near the top the first correct memory landed, which recall ignores.
 * <b>False answers</b> counts queries that should have returned nothing but returned something —
 * the failure a floor is supposed to prevent, and the one recall cannot see.
 *
 * <p>Run with {@code ./gradlew :memory-bench:run}. Requires the embedding model; without it there
 * is nothing to measure and the run says so rather than inventing numbers.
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
    ModelJarsEmbedder embedder;
    try {
      embedder = ModelJarsEmbedder.open(MODEL);
    } catch (RuntimeException e) {
      System.out.println("Embedding model unavailable, nothing to measure: " + e.getMessage());
      return;
    }

    try (embedder) {
      System.out.printf(
          "Retrieval sweep — %d memories, %d queries, k=%d, model %d-d%n%n",
          LabelledCorpus.MEMORIES.size(), LabelledCorpus.QUERIES.size(), K, embedder.dimension());
      System.out.println("  floor   recall@k      MRR   false answers");
      System.out.println("  -----   --------   ------   -------------");

      for (var floor : List.of(-1.0f, 0.0f, 0.1f, 0.2f, 0.3f, 0.4f, 0.5f)) {
        var result =
            evaluate(embedder, RetrievalSettings.defaults().withSimilarityFloor(floor), false);
        System.out.printf(
            "  %5.2f     %6.3f   %6.3f   %d of %d%n",
            floor, result.recall(), result.mrr(), result.falseAnswers(), result.shouldBeEmpty());
      }

      System.out.println();
      System.out.println("Same, with function words removed from lexical matching:");
      System.out.println("  floor   recall@k      MRR   false answers");
      System.out.println("  -----   --------   ------   -------------");
      for (var floor : List.of(0.0f, 0.2f, 0.4f)) {
        var result =
            evaluate(embedder, RetrievalSettings.defaults().withSimilarityFloor(floor), true);
        System.out.printf(
            "  %5.2f     %6.3f   %6.3f   %d of %d%n",
            floor, result.recall(), result.mrr(), result.falseAnswers(), result.shouldBeEmpty());
      }

      System.out.println();
      System.out.println(
          "Recall counts only queries with a right answer; false answers counts the rest.");
      System.out.println(
          "A floor that maximises recall while eliminating false answers is the one to take.");
    }
  }

  private record Result(double recall, double mrr, int falseAnswers, int shouldBeEmpty) {}

  /** Builds a store at these settings and scores every labelled query against it. */
  private static Result evaluate(
      ModelJarsEmbedder embedder, RetrievalSettings settings, boolean dropFunctionWords) {
    var textIndex =
        dropFunctionWords
            ? new Bm25TextIndex(text -> withoutFunctionWords(Tokenizer.standard().tokenize(text)))
            : new Bm25TextIndex();
    try (var store =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(embedder.dimension()),
            textIndex,
            settings)) {

      // Embed once per run rather than per setting; the vectors do not depend on the knobs.
      var embeddings = embeddingsFor();
      LabelledCorpus.MEMORIES.forEach(
          (id, text) ->
              store.remember(
                  MemoryRecord.create(id, SCOPE, MemoryType.SEMANTIC, text, Map.of(), T0),
                  embeddings.computeIfAbsent(id, key -> embedder.embed(text))));

      var recallSum = 0.0;
      var reciprocalRankSum = 0.0;
      var scored = 0;
      var falseAnswers = 0;
      var shouldBeEmpty = 0;

      for (var query : LabelledCorpus.QUERIES) {
        var returned =
            store
                .recall(
                    SCOPE, query.text(), embedder.embed(query.text()), K, MemoryFilter.any(), NOW)
                .stream()
                .map(MemoryRecord::id)
                .toList();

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

  private static Map<String, float[]> embeddingsFor() {
    return new LinkedHashMap<>();
  }

  /**
   * The commonest English function words. Present only to test whether they are what lets an
   * unrelated query match; a real stop-word list belongs in a tokenizer, not here.
   */
  private static final java.util.Set<String> FUNCTION_WORDS =
      java.util.Set.of(
          "a", "an", "the", "of", "to", "in", "on", "at", "for", "and", "or", "is", "are", "was",
          "were", "be", "by", "with", "from", "as", "that", "this", "it", "its", "how", "what",
          "when", "where", "who", "do", "does", "did", "my", "i");

  private static List<String> withoutFunctionWords(List<String> terms) {
    return terms.stream().filter(term -> !FUNCTION_WORDS.contains(term)).toList();
  }
}
