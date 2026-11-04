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

import com.integrallis.memory.api.inference.Reranker;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.bench.dataset.EvalSet;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

/**
 * The rerank arm's mechanics (#134 S3), with stub rerankers so the test can say exactly what the
 * stage must have done: it saw k x overFetch candidates from the same hybrid retrieval, its order
 * is the order returned, k is preserved whatever it returns, and a run whose stage never ran cannot
 * pass for a rerank arm.
 */
class DatasetSweepRerankTest {

  private static final int DIMENSION = 2;
  private static final int DOCUMENTS = 20;

  /** Records what it was asked to order and answers with a fixed policy. */
  private static final class StubReranker implements Reranker {
    private final java.util.function.Function<List<String>, List<Integer>> policy;
    private final List<List<String>> seen = new ArrayList<>();

    StubReranker(java.util.function.Function<List<String>, List<Integer>> policy) {
      this.policy = policy;
    }

    @Override
    public List<Integer> rerank(String query, List<String> documents) {
      seen.add(List.copyOf(documents));
      return policy.apply(documents);
    }
  }

  private static final StubReranker reversing() {
    return new StubReranker(
        documents ->
            IntStream.range(0, documents.size())
                .map(i -> documents.size() - 1 - i)
                .boxed()
                .toList());
  }

  private final Map<String, float[]> documentEmbeddings = new HashMap<>();
  private final Map<String, float[]> queryEmbeddings = new HashMap<>();

  /** One query over twenty documents that all mention its term, each a different distance away. */
  private EvalSet.Query query(String id) {
    var documents = new LinkedHashMap<String, String>();
    for (var i = 0; i < DOCUMENTS; i++) {
      var docId = "d" + i;
      documents.put(docId, "apple " + "filler ".repeat(i) + "document " + id + "-" + i);
      documentEmbeddings.put(id + '/' + docId, new float[] {1f, i / 10f});
    }
    queryEmbeddings.put(id, new float[] {1f, 0f});
    return new EvalSet.Query(id, "apple", documents, Set.of("d0", "d19"));
  }

  private static List<String> idsOf(List<String> contents, EvalSet.Query query) {
    var byContent = new HashMap<String, String>();
    query.documents().forEach((id, text) -> byContent.put(text, id));
    return contents.stream().map(byContent::get).toList();
  }

  private DatasetSweep.Result run(List<EvalSet.Query> queries, CountingReranker reranker, int k) {
    return DatasetSweep.evaluate(
        DIMENSION,
        queries,
        documentEmbeddings,
        queryEmbeddings,
        RetrievalSettings.defaults().hybrid(),
        k,
        reranker,
        3);
  }

  @Test
  void theRerankerSeesKTimesOverFetchCandidatesAndItsOrderIsWhatReturns() {
    var query = query("q1");
    var stub = reversing();
    var result = run(List.of(query), new CountingReranker("stub", stub), 2);

    assertThat(stub.seen).hasSize(1);
    var candidates = idsOf(stub.seen.getFirst(), query);
    assertThat(candidates).hasSize(6).doesNotHaveDuplicates();
    var outcome = result.perQuery().getFirst();
    assertThat(outcome.returned()).containsExactly(candidates.get(5), candidates.get(4));
  }

  @Test
  void theCandidatesAreTheSameHybridRetrievalTheNoRerankArmRanks() {
    var query = query("q1");
    var stub = new StubReranker(documents -> IntStream.range(0, documents.size()).boxed().toList());
    run(List.of(query), new CountingReranker("identity", stub), 2);
    var plain = run(List.of(query), null, 6);

    // The same set of six: the stage reorders the hybrid pool, it does not draw a different one.
    assertThat(idsOf(stub.seen.getFirst(), query))
        .containsExactlyInAnyOrderElementsOf(plain.perQuery().getFirst().returned());
  }

  @Test
  void kIsPreservedWhenTheRerankerReturnsFewerThanK() {
    var query = query("q1");
    var stub = new StubReranker(documents -> List.of(3));
    var result = run(List.of(query), new CountingReranker("dropping", stub), 5);

    var candidates = idsOf(stub.seen.getFirst(), query);
    assertThat(candidates).hasSize(15);
    // Its one choice first, then retrieval order fills the budget back to k.
    assertThat(result.perQuery().getFirst().returned())
        .containsExactly(
            candidates.get(3),
            candidates.get(0),
            candidates.get(1),
            candidates.get(2),
            candidates.get(4));
  }

  @Test
  void everyQueryIsOneCountedCallAndTheNoRerankArmMakesNone() {
    var queries = List.of(query("q1"), query("q2"), query("q3"));
    var reranker = new CountingReranker("stub", reversing());

    var reranked = run(queries, reranker, 5);
    var plain = run(queries, null, 5);

    assertThat(reranked.rerankCalls()).isEqualTo(3);
    assertThat(reranker.calls()).isEqualTo(3);
    assertThat(reranker.documents()).isEqualTo(45);
    assertThat(reranked.perQuery()).allSatisfy(q -> assertThat(q.rerankCalls()).isEqualTo(1));
    assertThat(plain.rerankCalls()).isZero();
    assertThat(reranked.perQuery()).allSatisfy(q -> assertThat(q.returned()).hasSize(5));
  }

  @Test
  void aRerankArmWhoseStageNeverRanFailsLoudly() {
    var reranker = new CountingReranker("stub", reversing());

    assertThatThrownBy(() -> DatasetSweep.requireRerankCalls("hybrid", reranker, 0))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("zero rerank calls");
    // The plain arm has no stage to prove.
    DatasetSweep.requireRerankCalls("hybrid", null, 0);
    DatasetSweep.requireRerankCalls("hybrid", reranker, 1);
  }
}
