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
package com.integrallis.memory.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Hybrid recall: semantic and lexical retrieval fused. The point of these tests is that the two
 * retrievers find different things, and fusing them finds both.
 */
class HybridRecallTest {

  private static final int DIMENSION = 3;
  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant T1 = Instant.parse("2026-04-01T00:00:00Z");

  private MemoryStore store;

  @BeforeEach
  void setUp() {
    store =
        new MemoryStore(
            new InMemoryDocumentStore(), new BruteForceVectorIndex(DIMENSION), new Bm25TextIndex());
  }

  @AfterEach
  void tearDown() {
    store.close();
  }

  private void remember(String id, String content, float... embedding) {
    store.remember(
        MemoryRecord.create(id, SCOPE, MemoryType.SEMANTIC, content, Map.of(), T0), embedding);
  }

  private List<String> recall(String text, float[] embedding, int k) {
    return store.recall(SCOPE, text, embedding, k, MemoryFilter.any(), T1).stream()
        .map(MemoryRecord::id)
        .toList();
  }

  // --- the reason hybrid exists ---------------------------------------------

  @Test
  void findsAMemoryOnlyTheKeywordIndexCanFind() {
    // The embedding points away from the query; only the exact token connects them.
    remember("byToken", "order SKU-99042 was refunded", 0, 0, 1);
    remember("byMeaning", "a reimbursement was issued", 1, 0, 0);

    assertThat(recall("SKU-99042", new float[] {1, 0, 0}, 10)).contains("byToken");
  }

  @Test
  void findsAMemoryOnlyTheVectorIndexCanFind() {
    // No shared token with the query text; only the embedding connects them.
    remember("byMeaning", "a reimbursement was issued", 1, 0, 0);
    remember("byToken", "unrelated wording entirely", 0, 0, 1);

    assertThat(recall("refund", new float[] {1, 0, 0}, 10)).contains("byMeaning");
  }

  @Test
  void aMemoryBothRetrieversRankWellOutranksOneOnlyOneFinds() {
    remember("agreedOn", "refund policy", 1, 0, 0); // strong on both
    remember("keywordOnly", "refund", 0, 0, 1); // lexical only
    remember("vectorOnly", "unrelated", 0.9f, 0.1f, 0); // semantic only

    assertThat(recall("refund policy", new float[] {1, 0, 0}, 3)).startsWith("agreedOn");
  }

  @Test
  void resultsCombineBothRetrieversRatherThanPickingOne() {
    remember("lexical", "SKU-99042", 0, 0, 1);
    remember("semantic", "reimbursement issued", 1, 0, 0);

    assertThat(recall("SKU-99042", new float[] {1, 0, 0}, 10))
        .containsExactlyInAnyOrder("lexical", "semantic");
  }

  // --- behaviour shared with semantic recall --------------------------------

  @Test
  void honoursTheFilter() {
    store.remember(
        MemoryRecord.create("s", SCOPE, MemoryType.SEMANTIC, "refund", Map.of(), T0),
        new float[] {1, 0, 0});
    store.remember(
        MemoryRecord.create("e", SCOPE, MemoryType.EPISODIC, "refund", Map.of(), T0),
        new float[] {1, 0, 0});

    var recalled =
        store
            .recall(
                SCOPE,
                "refund",
                new float[] {1, 0, 0},
                10,
                MemoryFilter.any().withTypeIds("episodic"),
                T1)
            .stream()
            .map(MemoryRecord::id)
            .toList();

    assertThat(recalled).containsExactly("e");
  }

  @Test
  void neverReachesAnotherTenantsMemories() {
    var other = MemoryScope.of("globex", "jordan");
    store.remember(
        MemoryRecord.create("theirs", other, MemoryType.SEMANTIC, "refund", Map.of(), T0),
        new float[] {1, 0, 0});

    assertThat(recall("refund", new float[] {1, 0, 0}, 10)).isEmpty();
  }

  @Test
  void recordsTheAccessOnReturnedMemories() {
    remember("m1", "refund policy", 1, 0, 0);

    store.recall(SCOPE, "refund", new float[] {1, 0, 0}, 10, MemoryFilter.any(), T1);

    assertThat(store.get(SCOPE, "m1").orElseThrow().accessCount()).isEqualTo(1);
  }

  @Test
  void honoursK() {
    remember("m1", "refund", 1, 0, 0);
    remember("m2", "refund", 1, 0, 0);
    remember("m3", "refund", 1, 0, 0);

    assertThat(recall("refund", new float[] {1, 0, 0}, 2)).hasSize(2);
  }

  @Test
  void erasedMemoriesLeaveBothIndexes() {
    remember("m1", "refund SKU-99042", 1, 0, 0);

    // Removal is segment erasure (#470): there is no single-record hard delete.
    store.erase(SCOPE, "req-1", T1, "dpo", true);

    assertThat(recall("SKU-99042", new float[] {1, 0, 0}, 10)).isEmpty();
  }

  @Test
  void invalidatedMemoriesDropOutOfBothIndexes() {
    remember("m1", "SKU-99042 in Denver", 1, 0, 0);
    store.invalidate(SCOPE, "m1", T0);

    var asOfNow =
        store.recall(
            SCOPE, "SKU-99042", new float[] {1, 0, 0}, 10, MemoryFilter.any().validAt(T1), T1);

    assertThat(asOfNow).isEmpty();
  }

  @Test
  void erasureRemovesMemoriesFromBothIndexes() {
    remember("m1", "SKU-99042", 1, 0, 0);

    store.erase(SCOPE, "req-1", T1, "dpo@acme", true);

    assertThat(recall("SKU-99042", new float[] {1, 0, 0}, 10)).isEmpty();
  }

  // --- the verbatim-recall invariant ----------------------------------------

  @Test
  void theOriginalMemoryIsAlwaysRecoverableVerbatim() {
    // arXiv 2608.28978 measured graph memory losing to flat vector retrieval precisely because
    // decomposing a turn into entities discards the surface form: judged correctness on questions
    // needing a specific prior turn fell from 0.911 to 0.607. Structure must therefore only ever be
    // added alongside the raw memory, never substituted for it.
    var verbatim =
        "Recommend the Aeron chair, size B, in graphite — order SKU-99042 by 2026-03-14.";
    remember("m1", verbatim, 1, 0, 0);

    assertThat(store.get(SCOPE, "m1").orElseThrow().content()).isEqualTo(verbatim);
    assertThat(recall("SKU-99042", new float[] {0, 0, 1}, 10)).contains("m1");
    assertThat(recall("2026-03-14", new float[] {0, 0, 1}, 10)).contains("m1");
  }

  @Test
  void exactDetailsSurviveThatAnEmbeddingWouldBlurTogether() {
    // Two memories a summariser or entity extractor would likely conflate, with embeddings that
    // do not distinguish them at all — the detail survives only because the text is kept verbatim.
    remember("graphite", "the Aeron chair in graphite", 1, 0, 0);
    remember("carbon", "the Aeron chair in carbon", 1, 0, 0);

    assertThat(recall("graphite", new float[] {1, 0, 0}, 1)).containsExactly("graphite");
    assertThat(recall("carbon", new float[] {1, 0, 0}, 1)).containsExactly("carbon");
  }

  // --- keeping non-candidates out of the ranking ----------------------------

  @Test
  void semanticallyUnrelatedMemoriesDoNotDiluteTheRanking() {
    // "wanted" is found by text; "unrelated" is orthogonal to the query and matches no token, so
    // it is not a candidate by either measure and must not appear at all.
    remember("wanted", "order SKU-99042", 0, 0, 1);
    remember("unrelated", "nothing in common", 0, 1, 0);

    assertThat(recall("SKU-99042", new float[] {1, 0, 0}, 10)).containsExactly("wanted");
  }

  @Test
  void anOrthogonalMemoryCannotOutrankALexicalMatch() {
    // The exact failure the fusion spec documents: without a similarity floor, the vector
    // retriever's arbitrary ordering of unrelated memories cancels the lexical signal.
    remember("exact", "graphite finish", 0, 0, 1);
    remember("orthogonalA", "unrelated one", 0, 1, 0);
    remember("orthogonalB", "unrelated two", 0, 1, 0);

    assertThat(recall("graphite", new float[] {1, 0, 0}, 1)).containsExactly("exact");
  }

  @Test
  void aMemoryPointingAwayFromTheQueryIsNotASemanticCandidate() {
    remember("opposed", "opposite direction entirely", -1, 0, 0);

    // Negative similarity is worse than unrelated; it must not be padded into the results.
    assertThat(recall("something else", new float[] {1, 0, 0}, 10)).isEmpty();
  }

  // --- degradation and invariants -------------------------------------------

  @Test
  void withoutALexicalIndexHybridRecallFallsBackToSemantic() {
    try (var semanticOnly =
        new MemoryStore(new InMemoryDocumentStore(), new BruteForceVectorIndex(DIMENSION))) {
      semanticOnly.remember(
          MemoryRecord.create("m1", SCOPE, MemoryType.SEMANTIC, "SKU-99042", Map.of(), T0),
          new float[] {1, 0, 0});

      var recalled =
          semanticOnly.recall(
              SCOPE, "SKU-99042", new float[] {1, 0, 0}, 10, MemoryFilter.any(), T1);

      assertThat(recalled).extracting(MemoryRecord::id).containsExactly("m1");
    }
  }

  @Test
  void rejectsANonPositiveK() {
    assertThatIllegalArgumentException()
        .isThrownBy(
            () -> store.recall(SCOPE, "q", new float[] {1, 0, 0}, 0, MemoryFilter.any(), T1));
  }
}
