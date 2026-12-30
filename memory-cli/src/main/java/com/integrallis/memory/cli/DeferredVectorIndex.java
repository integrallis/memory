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
package com.integrallis.memory.cli;

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.query.ScoredId;
import com.integrallis.memory.api.store.CommitResult;
import com.integrallis.memory.api.store.VectorIndex;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * A new, absent collection whose dimension is needed only when vectors are first used. The owning
 * backend holds the store lock. Existing collection directories must never use this wrapper: their
 * recipe checks, restore handling and physical purge remain eager.
 */
final class DeferredVectorIndex implements VectorIndex {
  private final Supplier<VectorIndex> factory;
  private VectorIndex delegate;
  private boolean closed;

  DeferredVectorIndex(Supplier<VectorIndex> factory) {
    this.factory = Objects.requireNonNull(factory, "factory");
  }

  private void requireOpen() {
    if (closed) throw new IllegalStateException("vector index is closed");
  }

  private VectorIndex open() {
    requireOpen();
    if (delegate == null) delegate = Objects.requireNonNull(factory.get(), "vector index");
    return delegate;
  }

  @Override
  public synchronized int dimension() {
    return open().dimension();
  }

  @Override
  public synchronized void upsert(MemoryRecord record, float[] vector) {
    open().upsert(record, vector);
  }

  @Override
  public synchronized boolean upsertRecord(MemoryRecord record) {
    requireOpen();
    return delegate != null && delegate.upsertRecord(record);
  }

  @Override
  public synchronized boolean needsRefresh(MemoryRecord record) {
    requireOpen();
    return delegate != null && delegate.needsRefresh(record);
  }

  @Override
  public synchronized boolean needsReembedding(MemoryRecord record) {
    requireOpen();
    return delegate != null && delegate.needsReembedding(record);
  }

  @Override
  public synchronized boolean delete(MemoryScope scope, String id) {
    requireOpen();
    return delegate != null && delegate.delete(scope, id);
  }

  @Override
  public synchronized boolean contains(MemoryScope scope, String id) {
    requireOpen();
    return delegate != null && delegate.contains(scope, id);
  }

  @Override
  public synchronized Optional<float[]> vectorOf(MemoryScope scope, String id) {
    requireOpen();
    return delegate == null ? Optional.empty() : delegate.vectorOf(scope, id);
  }

  @Override
  public synchronized int size() {
    requireOpen();
    return delegate == null ? 0 : delegate.size();
  }

  @Override
  public synchronized List<ScoredId> search(float[] query, int k, MemoryFilter filter) {
    return open().search(query, k, filter);
  }

  @Override
  public synchronized Map<String, String> embeddingSpace() {
    requireOpen();
    return delegate == null ? Map.of() : delegate.embeddingSpace();
  }

  @Override
  public synchronized Map<String, String> diagnostics() {
    requireOpen();
    return delegate == null ? Map.of() : delegate.diagnostics();
  }

  @Override
  public synchronized CommitResult commit() {
    requireOpen();
    return delegate == null ? new CommitResult(0) : delegate.commit();
  }

  @Override
  public synchronized void clear() {
    requireOpen();
    if (delegate != null) delegate.clear();
  }

  @Override
  public synchronized void compact() {
    requireOpen();
    if (delegate != null) delegate.compact();
  }

  @Override
  public synchronized void close() {
    if (closed) return;
    closed = true;
    if (delegate != null) delegate.close();
  }
}
