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

import com.integrallis.memory.bench.dataset.EvalSet;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Embedding prefixes (#184) reach the embedder's input and nothing else. The query and documents
 * the store and the lexical channel see are the raw ones, so the lexical line cannot move with a
 * prefix set.
 */
class DatasetSweepPrefixTest {

  private static final DatasetSweep.EmbeddingPrefixes PREFIXED =
      new DatasetSweep.EmbeddingPrefixes("test", "Q: ", "D: ");
  private static final DatasetSweep.EmbeddingPrefixes NONE =
      new DatasetSweep.EmbeddingPrefixes("none", "", "");

  private static EvalSet.Query query(String id) {
    var documents = new LinkedHashMap<String, String>();
    documents.put("a", "apple pie recipe " + id);
    documents.put("b", "banana bread " + id);
    return new EvalSet.Query(id, "apple " + id, documents, Set.of("a"));
  }

  @Test
  void prefixesEveryQueryAndDocumentInKeyOrder() {
    var keys = new ArrayList<String>();
    var q1 = query("q1");
    var texts = DatasetSweep.embeddingInputs(List.of(q1, query("q2")), PREFIXED, keys);

    assertThat(keys).containsExactly("q1", "q1/a", "q1/b", "q2", "q2/a", "q2/b");
    assertThat(texts)
        .containsExactly(
            "Q: apple q1",
            "D: apple pie recipe q1",
            "D: banana bread q1",
            "Q: apple q2",
            "D: apple pie recipe q2",
            "D: banana bread q2");
    // The query and documents themselves are untouched; only the embedder's input carries it.
    assertThat(q1.text()).isEqualTo("apple q1");
    assertThat(q1.documents()).containsEntry("a", "apple pie recipe q1");
  }

  @Test
  void noneEmbedsTheRawText() {
    var keys = new ArrayList<String>();
    var texts = DatasetSweep.embeddingInputs(List.of(query("q1")), NONE, keys);

    assertThat(texts).containsExactly("apple q1", "apple pie recipe q1", "banana bread q1");
  }

  /** LoCoMo's question ids carry a slash (#723); a slash must not file a query as a document. */
  @Test
  void aQueryWhoseIdCarriesASlashIsFiledAsAQuery() {
    var keys = new ArrayList<String>();
    var queries = List.of(query("conv-26/qa0"), query("q2"));
    var texts = DatasetSweep.embeddingInputs(queries, NONE, keys);
    var vectors = new ArrayList<float[]>();
    for (var i = 0; i < texts.size(); i++) {
      vectors.add(new float[] {i});
    }
    var queryEmbeddings = new java.util.HashMap<String, float[]>();
    var documentEmbeddings = new java.util.HashMap<String, float[]>();

    DatasetSweep.route(queries, keys, vectors, queryEmbeddings, documentEmbeddings);

    assertThat(queryEmbeddings).containsOnlyKeys("conv-26/qa0", "q2");
    assertThat(queryEmbeddings.get("conv-26/qa0")).containsExactly(0f);
    assertThat(documentEmbeddings)
        .containsOnlyKeys("conv-26/qa0/a", "conv-26/qa0/b", "q2/a", "q2/b");
  }

  @Test
  void describeEscapesControlCharacters() {
    var prefixes = new DatasetSweep.EmbeddingPrefixes("x", "Instruct: t\nQuery:", "");

    assertThat(prefixes.describe()).isEqualTo("x query=\"Instruct: t\\nQuery:\" document=\"\"");
  }
}
