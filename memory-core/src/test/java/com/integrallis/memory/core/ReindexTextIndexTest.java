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

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Reindexing after a restart when the vector index survived it and the text index did not (#199).
 *
 * <p>A persistent vector index (vectors' collection under a data directory) comes back holding
 * every record, while the BM25 index lives in memory and comes back empty. {@code reindex} used to
 * fill the text index only for records missing from the vector index, so after such a restart the
 * lexical half of hybrid recall held nothing and recall was silently semantic-only.
 */
class ReindexTextIndexTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-02T00:00:00Z");

  @Test
  @DisplayName("records the vector index already holds are still put in an empty text index")
  void fillsTheTextIndexWhenTheVectorIndexSurvived() {
    var documents = new InMemoryDocumentStore();
    var vectors = new BruteForceVectorIndex(3);
    var record =
        MemoryRecord.create("m1", SCOPE, MemoryType.SEMANTIC, "invoice ZX-4410", Map.of(), T0);
    // Not closed: closing a store closes its indexes, and this vector index stands for one that
    // survives the restart.
    var first =
        new MemoryStore(documents, vectors, new Bm25TextIndex(), RetrievalSettings.defaults());
    first.remember(record, new float[] {1, 0, 0});

    // The restart: same documents, the same (surviving) vector index, a fresh text index.
    var text = new Bm25TextIndex();
    var embedded = new AtomicInteger();
    var restarted = new MemoryStore(documents, vectors, text, RetrievalSettings.defaults());
    var reembedded =
        restarted.reindex(
            List.of(SCOPE),
            content -> {
              embedded.incrementAndGet();
              return new float[] {1, 0, 0};
            });

    assertThat(embedded).as("nothing re-embedded: the vectors survived").hasValue(0);
    assertThat(reembedded).isZero();
    assertThat(text.contains(SCOPE, "m1")).as("the lexical index holds the record again").isTrue();
    assertThat(text.search("ZX-4410", 5)).extracting(hit -> hit.id()).containsExactly("m1");
  }
}
