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
package com.integrallis.memory.inference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.abort;

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * The whole pipeline on vectors from a real model, in this process.
 *
 * <p>Every other test supplies embeddings by hand, which proves the machinery moves numbers around
 * correctly but cannot show that recall is <em>semantic</em>. These tests retrieve memories that
 * share no words with the query, which only works if the vectors carry meaning.
 *
 * <p>They skip rather than fail when the model cannot be loaded, so an offline build stays green;
 * under CI (the {@code CI} environment variable set) a model that cannot load fails the build.
 */
class RealEmbeddingRecallTest {

  private static final String MODEL =
      "org.modeljars.huggingface:second-state.all-minilm-l6-v2-embedding-gguf.q4_k_m:2.0.0-q4_k_m.2";

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant T1 = Instant.parse("2026-04-01T00:00:00Z");

  private static ModelJarsEmbedder embedder;
  private static MemoryStore store;

  @BeforeAll
  static void openModel() {
    try {
      embedder = ModelJarsEmbedder.open(MODEL);
    } catch (RuntimeException | LinkageError e) {
      // CI restores the model-weights cache and may download on a miss, so there a missing model
      // is a broken build, not a skip (as S3FloorRestoreTest treats a missing Docker).
      if (System.getenv("CI") != null) {
        throw new IllegalStateException("CI must run the real-embedder tests: " + MODEL, e);
      }
      abort("embedding model unavailable, skipping: " + e.getMessage());
    }
    store =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(embedder.dimension()),
            new Bm25TextIndex());

    remember("refund", "Refunds are available within thirty days of purchase.");
    remember("shipping", "Orders usually arrive five to seven business days after dispatch.");
    remember("chair", "Recommended the Aeron chair in graphite, order SKU-99042.");
  }

  @AfterAll
  static void closeModel() {
    if (store != null) {
      store.close();
    }
    if (embedder != null) {
      embedder.close();
    }
  }

  private static void remember(String id, String content) {
    store.remember(
        MemoryRecord.create(id, SCOPE, MemoryType.SEMANTIC, content, Map.of(), T0),
        embedder.embed(content));
  }

  private static List<String> recall(String query, int k) {
    return store.recall(SCOPE, query, embedder.embed(query), k, MemoryFilter.any(), T1).stream()
        .map(MemoryRecord::id)
        .toList();
  }

  @Test
  void theModelReportsTheDimensionTheIndexWasBuiltFor() {
    assertThat(embedder.dimension()).isEqualTo(384);
  }

  @Test
  void embeddingIsDeterministic() {
    // A memory must not drift out from under its own index between writes.
    assertThat(embedder.embed("a stable sentence")).isEqualTo(embedder.embed("a stable sentence"));
  }

  @Test
  void retrievesByMeaningWhenNoWordIsShared() {
    // "money back" appears nowhere in the stored memory; only the meaning connects them.
    assertThat(recall("how do I get my money back?", 1)).containsExactly("refund");
  }

  @Test
  void distinguishesBetweenTopicsThatShareVocabulary() {
    assertThat(recall("when will my parcel turn up?", 1)).containsExactly("shipping");
  }

  @Test
  void exactIdentifiersStillWinThroughTheLexicalIndex() {
    // The verbatim-recall invariant, now against real vectors: an embedding blurs an order code,
    // and the keyword index is what still finds it.
    assertThat(recall("SKU-99042", 1)).containsExactly("chair");
  }

  @Test
  void unrelatedTextScoresAtOrBelowZero_soTheSimilarityFloorDoesItsJob() {
    // Measured rather than assumed: a sentence about astronomy against one about refunds scores
    // slightly negative (about -0.03), so the engine's zero floor genuinely excludes it. Related
    // text scores far higher. The floor is doing real work on the semantic side.
    var refundText = "Refunds are available within thirty days of purchase.";
    var unrelated =
        cosine(embedder.embed("orbital mechanics of binary stars"), embedder.embed(refundText));
    var related = cosine(embedder.embed("how do I get my money back?"), embedder.embed(refundText));

    assertThat(related).isGreaterThan(unrelated);
    assertThat(unrelated).isLessThanOrEqualTo(0.0f);
  }

  @Test
  void anUnrelatedQueryScoresPositivelyAgainstSomeMemories() {
    var unrelated = embedder.embed("orbital mechanics binary stars");
    var scores =
        java.util.stream.Stream.of(
                "Refunds are available within thirty days of purchase.",
                "Orders usually arrive five to seven business days after dispatch.",
                "Recommended the Aeron chair in graphite, order SKU-99042.")
            .map(text -> cosine(unrelated, embedder.embed(text)))
            .toList();

    // Measured, and the reason the zero floor is not enough on its own: an unrelated query is
    // negative against some memories and positive against others, so zero excludes only part of
    // the noise. A threshold that reliably declines to answer sits above zero, and picking it is a
    // measurement, not a guess — which is why it is a benchmark knob rather than a constant.
    assertThat(scores).anyMatch(score -> score > 0.0f).as("some unrelated pairs score positive");
    assertThat(recall("orbital mechanics binary stars", 3)).isNotEmpty();
  }

  private static float cosine(float[] a, float[] b) {
    double dot = 0;
    double normA = 0;
    double normB = 0;
    for (var i = 0; i < a.length; i++) {
      dot += (double) a[i] * b[i];
      normA += (double) a[i] * a[i];
      normB += (double) b[i] * b[i];
    }
    return (float) (dot / (Math.sqrt(normA) * Math.sqrt(normB)));
  }
}
