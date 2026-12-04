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
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.query.ScoredId;
import com.integrallis.memory.api.store.CommitResult;
import com.integrallis.memory.api.store.VectorIndex;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * #339: an access-time touch is not a vector-index write.
 *
 * <p>A touch changes {@code lastAccessedAt} and {@code accessCount} and nothing else; no vector
 * index stores either. On main every touching recall still re-published each returned record to the
 * vector index, and on the persistent vectors route that staged work turned every recall into a
 * whole new generation on disk. These tests pin the cadence at the SPI: a recall makes no {@code
 * upsertRecord} call, the access is still recorded where it is read from, and the write paths that
 * do change indexed attributes still reach the index.
 */
class TouchCommitCadenceTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant T1 = Instant.parse("2026-03-02T00:00:00Z");

  /** Counts the calls that publish to the index, delegating everything to the exact scan. */
  private static final class CountingIndex implements VectorIndex {
    private final VectorIndex delegate = new BruteForceVectorIndex(2);
    final AtomicInteger upserts = new AtomicInteger();
    final AtomicInteger recordUpserts = new AtomicInteger();

    @Override
    public int dimension() {
      return delegate.dimension();
    }

    @Override
    public void upsert(MemoryRecord record, float[] vector) {
      upserts.incrementAndGet();
      delegate.upsert(record, vector);
    }

    @Override
    public boolean upsertRecord(MemoryRecord record) {
      recordUpserts.incrementAndGet();
      return delegate.upsertRecord(record);
    }

    @Override
    public boolean delete(com.integrallis.memory.api.model.MemoryScope segment, String id) {
      return delegate.delete(segment, id);
    }

    @Override
    public boolean contains(com.integrallis.memory.api.model.MemoryScope segment, String id) {
      return delegate.contains(segment, id);
    }

    @Override
    public Optional<float[]> vectorOf(
        com.integrallis.memory.api.model.MemoryScope segment, String id) {
      return delegate.vectorOf(segment, id);
    }

    @Override
    public boolean needsRefresh(MemoryRecord record) {
      return delegate.needsRefresh(record);
    }

    @Override
    public boolean needsReembedding(MemoryRecord record) {
      return delegate.needsReembedding(record);
    }

    @Override
    public int size() {
      return delegate.size();
    }

    @Override
    public List<ScoredId> search(float[] query, int k, MemoryFilter filter) {
      return delegate.search(query, k, filter);
    }

    @Override
    public CommitResult commit() {
      return delegate.commit();
    }

    @Override
    public void compact() {
      delegate.compact();
    }

    @Override
    public void clear() {
      delegate.clear();
    }

    @Override
    public void close() {
      delegate.close();
    }
  }

  private static MemoryRecord record(String id, String content) {
    return MemoryRecord.create(id, SCOPE, MemoryType.SEMANTIC, content, Map.of(), T0);
  }

  @Test
  @DisplayName("a touching recall writes nothing to the vector index")
  void recallDoesNotRepublishToTheVectorIndex() {
    var index = new CountingIndex();
    try (var store = new MemoryStore(new InMemoryDocumentStore(), index, new Bm25TextIndex())) {
      store.remember(record("a", "jordan lives in berlin"), new float[] {1, 0});
      store.remember(record("b", "jordan works at acme"), new float[] {0, 1});

      var recalled = store.recall(SCOPE, new float[] {1, 0.2f}, 2, MemoryFilter.any(), T1);
      assertThat(recalled).extracting(MemoryRecord::id).containsExactly("a", "b");
      recalled = store.recall(SCOPE, "berlin", new float[] {1, 0}, 2, MemoryFilter.any(), T1);
      assertThat(recalled).isNotEmpty();

      assertThat(index.recordUpserts).hasValue(0);
      assertThat(index.upserts).hasValue(2);
    }
  }

  @Test
  @DisplayName("the access is still recorded in the store a read comes from")
  void accessIsStillRecorded() {
    var index = new CountingIndex();
    try (var store = new MemoryStore(new InMemoryDocumentStore(), index, new Bm25TextIndex())) {
      store.remember(record("a", "jordan lives in berlin"), new float[] {1, 0});

      store.recall(SCOPE, new float[] {1, 0}, 1, MemoryFilter.any(), T1);
      store.recall(SCOPE, "berlin", new float[] {1, 0}, 1, MemoryFilter.any(), T1);

      var stored = store.get(SCOPE, "a").orElseThrow();
      assertThat(stored.accessCount()).isEqualTo(2L);
      assertThat(stored.lastAccessedAt()).isEqualTo(T1);
    }
  }

  @Test
  @DisplayName("a write that changes indexed attributes still reaches the vector index")
  void invalidationStillRepublishes() {
    var index = new CountingIndex();
    try (var store = new MemoryStore(new InMemoryDocumentStore(), index, new Bm25TextIndex())) {
      store.remember(record("a", "jordan lives in berlin"), new float[] {1, 0});

      assertThat(store.invalidate(SCOPE, "a", T1)).isTrue();

      assertThat(index.recordUpserts).hasValue(1);
      // The validity window is pushed down to the index, so a query at T1 no longer sees it there.
      assertThat(index.search(new float[] {1, 0}, 1, MemoryFilter.any().validAt(T1))).isEmpty();
    }
  }
}
