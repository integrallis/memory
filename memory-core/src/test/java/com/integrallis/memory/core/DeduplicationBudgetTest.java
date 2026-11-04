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
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Deduplication sizes its neighbour search by the live memories, so the search must count only live
 * memories too (class 2, a size measured in one population and spent in another). Retired memories
 * stay indexed; without a validity filter they take slots, and a live duplicate ranked behind a
 * retired one was never examined.
 */
class DeduplicationBudgetTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");

  private final MemoryStore store =
      new MemoryStore(
          new InMemoryDocumentStore(),
          new BruteForceVectorIndex(3),
          new Bm25TextIndex(),
          RetrievalSettings.defaults());
  private final Compaction compaction = new Compaction("curation");

  @AfterEach
  void tearDown() {
    store.close();
  }

  private void remember(String id, String content, Instant at, float... vector) {
    store.remember(
        MemoryRecord.create(id, SCOPE, MemoryType.SEMANTIC, content, Map.of(), at), vector);
  }

  @Test
  void aLiveDuplicateRankedBehindARetiredOneIsStillRetired() {
    remember("original", "Jordan prefers window seats.", T0, 1.0f, 0.0f, 0.0f);
    remember(
        "restatement",
        "Jordan likes to sit by the window.",
        T0.plus(Duration.ofDays(1)),
        0.995f,
        0.0998f,
        0.0f);
    var first = compaction.deduplicate(store, SCOPE, 0.95, T0.plus(Duration.ofDays(2)));
    assertThat(first.deduplicated()).isEqualTo(1);

    // Cosine 0.97 to the original: a duplicate, but ranked behind the retired restatement (0.995).
    remember(
        "again", "Jordan wants a window seat.", T0.plus(Duration.ofDays(3)), 0.97f, 0.243f, 0.0f);
    var second = compaction.deduplicate(store, SCOPE, 0.95, T0.plus(Duration.ofDays(4)));

    assertThat(second.deduplicated()).isEqualTo(1);
    assertThat(
            store
                .get(SCOPE, "again")
                .orElseThrow()
                .validity()
                .isValidAt(T0.plus(Duration.ofDays(4))))
        .isFalse();
  }
}
