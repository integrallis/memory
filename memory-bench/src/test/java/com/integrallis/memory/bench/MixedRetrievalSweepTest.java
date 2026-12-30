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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.bench.dataset.EvalSet;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class MixedRetrievalSweepTest {
  private static EvalSet.Query query(
      String id, String text, Map<String, String> docs, String gold) {
    return new EvalSet.Query(id, text, docs, Set.of(gold));
  }

  @Test
  void freshInputPreparationEmbedsAllUniqueTextsAndRefusesOverwrite(
      @org.junit.jupiter.api.io.TempDir java.nio.file.Path directory) throws Exception {
    var corpus =
        MixedRetrievalSweep.prepare(
            Map.of(
                "a",
                List.of(query("q", "question", Map.of("d", "document", "alias", "document"), "d"))),
            1);
    var seen = new java.util.ArrayList<String>();
    com.integrallis.memory.api.inference.Embedder embedder =
        text -> {
          seen.add(text);
          return new float[] {1, 0};
        };
    var file = directory.resolve("fresh.vec");
    MixedRetrievalInputs.write(corpus, file, embedder, 2);
    assertThat(seen).containsExactlyInAnyOrder("question", "document");
    var cache = EmbeddingCache.readRecords(file);
    MixedRetrievalSweep.validateVectors(corpus, cache, 2);
    assertThat(cache).hasSize(2);
    var before = java.nio.file.Files.readAllBytes(file);
    assertThatThrownBy(() -> MixedRetrievalInputs.write(corpus, file, embedder, 2))
        .isInstanceOf(java.nio.file.FileAlreadyExistsException.class);
    assertThat(java.nio.file.Files.readAllBytes(file)).isEqualTo(before);
    assertThat(seen).hasSize(2);
  }

  @Test
  void invalidEmbeddingFailsInputPreparation(
      @org.junit.jupiter.api.io.TempDir java.nio.file.Path directory) {
    var corpus =
        MixedRetrievalSweep.prepare(
            Map.of("a", List.of(query("q", "question", Map.of("d", "document"), "d"))), 1);
    com.integrallis.memory.api.inference.Embedder embedder = text -> new float[] {Float.NaN, 0};
    assertThatThrownBy(
            () -> MixedRetrievalInputs.write(corpus, directory.resolve("invalid.vec"), embedder, 2))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void identicalTextSharesIdentityButChangedBodiesAndSourceQueryIdsRemainDistinct() {
    var a = query("same-id", "where", Map.of("title", "shared text"), "title");
    var b =
        query(
            "same-id",
            "where else",
            Map.of("title", "different text", "alias", "shared text"),
            "title");
    var corpus = MixedRetrievalSweep.prepare(Map.of("a", List.of(a), "b", List.of(b)), 1);
    assertThat(corpus.documents()).hasSize(2);
    assertThat(corpus.questions()).hasSize(2);
    assertThat(corpus.sourceIds().get("a")).isSubsetOf(corpus.sourceIds().get("b"));
    assertThat(corpus.questions().get(0).gold())
        .doesNotContainAnyElementsOf(corpus.questions().get(1).gold());
    assertThat(corpus.questions().get(0).source()).isEqualTo("a");
    assertThat(corpus.questions().get(1).source()).isEqualTo("b");
  }

  @Test
  void missingQuestionsOrRepeatedIdsCannotShrinkTheDenominator() {
    var q = query("q", "query", Map.of("d", "document"), "d");
    assertThatThrownBy(() -> MixedRetrievalSweep.prepare(Map.of("a", List.of(q)), 2))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> MixedRetrievalSweep.prepare(Map.of("a", List.of(q, q)), 2))
        .isInstanceOf(IllegalArgumentException.class);
    var blank = query("", "query", Map.of("d", "document"), "d");
    assertThatThrownBy(() -> MixedRetrievalSweep.prepare(Map.of("a", List.of(blank)), 1))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void missingWrongDimensionAndNonfiniteVectorsFailBeforeRetrieval() {
    var q = query("q", "question", Map.of("d", "document"), "d");
    var corpus = MixedRetrievalSweep.prepare(Map.of("a", List.of(q)), 1);
    var cache = new LinkedHashMap<String, float[]>();
    cache.put(EmbeddingCache.digest("question"), new float[] {1, 0});
    assertThatThrownBy(() -> MixedRetrievalSweep.validateVectors(corpus, cache, 2))
        .isInstanceOf(IllegalArgumentException.class);
    cache.put(EmbeddingCache.digest("document"), new float[] {1});
    assertThatThrownBy(() -> MixedRetrievalSweep.validateVectors(corpus, cache, 2))
        .isInstanceOf(IllegalArgumentException.class);
    cache.put(EmbeddingCache.digest("document"), new float[] {Float.NaN, 0});
    assertThatThrownBy(() -> MixedRetrievalSweep.validateVectors(corpus, cache, 2))
        .isInstanceOf(IllegalArgumentException.class);
    cache.put(EmbeddingCache.digest("document"), new float[] {1, 0});
    MixedRetrievalSweep.validateVectors(corpus, cache, 2);
  }

  @Test
  void realGlobalRecallSeesOtherSourcesAndTheOracleCannot() {
    var first = Map.of("target", "topic reference");
    var other = new LinkedHashMap<String, String>();
    for (int i = 0; i < 8; i++) other.put("d" + i, "topic topic topic competitor " + i);
    var corpus =
        MixedRetrievalSweep.prepare(
            Map.of(
                "a", List.of(query("q", "topic", first, "target")),
                "b", List.of(query("q", "topic", other, "d0"))),
            1);
    var vectors = new LinkedHashMap<String, float[]>();
    vectors.put(EmbeddingCache.digest("topic"), new float[] {1, 0});
    corpus
        .documents()
        .values()
        .forEach(t -> vectors.put(EmbeddingCache.digest(t), new float[] {1, 0}));
    var observations = MixedRetrievalSweep.evaluate(corpus, vectors, 2, "lexical", 1);
    var global =
        observations.stream()
            .filter(o -> o.source().equals("a") && o.arm().equals("G"))
            .findFirst()
            .orElseThrow();
    var oracle =
        observations.stream()
            .filter(o -> o.source().equals("a") && o.arm().equals("O"))
            .findFirst()
            .orElseThrow();
    assertThat(global.returned()).hasSize(5);
    assertThat(global.returned()).isNotEqualTo(oracle.returned());
    assertThat(oracle.returned()).containsExactlyElementsOf(corpus.sourceIds().get("a"));
    assertThat(observations)
        .isEqualTo(MixedRetrievalSweep.evaluate(corpus, vectors, 2, "lexical", 1));
  }

  @Test
  void recallDoesNotWriteAccessHistory() {
    try (var store =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(2),
            new Bm25TextIndex(),
            RetrievalSettings.defaults())) {
      var record =
          MemoryRecord.create(
              "record",
              MixedRetrievalSweep.SCOPE,
              MemoryType.SEMANTIC,
              "topic",
              Map.of(),
              EvalSet.TIMELESS);
      store.remember(record, new float[] {1, 0});
      var q = new MixedRetrievalSweep.Question("a", "q", "topic", Set.of("record"));
      assertThat(MixedRetrievalSweep.recall(store, q, new float[] {1, 0}))
          .containsExactly("record");
      assertThat(MixedRetrievalSweep.recall(store, q, new float[] {1, 0}))
          .containsExactly("record");
      assertThat(store.get(MixedRetrievalSweep.SCOPE, "record")).contains(record);
    }
  }
}
