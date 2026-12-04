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
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.query.ScoredId;
import com.integrallis.memory.api.store.CommitResult;
import com.integrallis.memory.api.store.VectorIndex;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;

/**
 * The vector index of a command that neither searches nor embeds (#199).
 *
 * <p>Reads by id, listings and the journal never consult a vector index, but the facade is built
 * with one. Opening the store's persisted index would cost a read of its files, and building an
 * in-memory one needs a dimension that only the model or the recorded recipe can give. This stands
 * in for neither: it holds nothing, and anything that would search it or put a vector in it fails
 * loudly, so a command that was wrongly classified as never embedding is a visible error rather
 * than a recall that silently returns nothing.
 *
 * <p>{@link #upsertRecord} answers false, the SPI's "no such id": a record rewrite (a retraction)
 * in a store whose vector index has not been built yet has no vector to refresh, and the index
 * built later is built from the records as they then are.
 */
final class UnopenedVectorIndex implements VectorIndex {

  private final OptionalInt dimension;

  /** The persisted collection this command left unopened, if the store holds one. */
  private final java.util.Optional<java.nio.file.Path> collection;

  /**
   * @param dimension the store's recorded dimension, when its recipe records one
   */
  UnopenedVectorIndex(OptionalInt dimension) {
    this(dimension, java.util.Optional.empty());
  }

  /**
   * @param dimension the store's recorded dimension, when its recipe records one
   * @param collection the persisted collection left unopened, when the store holds one
   */
  UnopenedVectorIndex(OptionalInt dimension, java.util.Optional<java.nio.file.Path> collection) {
    this.dimension = dimension;
    this.collection = collection;
  }

  private static IllegalStateException unopened(String what) {
    return new IllegalStateException(
        "this command opened no vector index, so it cannot " + what + " (#199)");
  }

  @Override
  public int dimension() {
    return dimension.orElseThrow(() -> unopened("report a dimension nothing recorded"));
  }

  @Override
  public void upsert(MemoryRecord record, float[] vector) {
    throw unopened("store a vector");
  }

  @Override
  public boolean upsertRecord(MemoryRecord record) {
    return false;
  }

  @Override
  public boolean delete(com.integrallis.memory.api.model.MemoryScope segment, String id) {
    throw unopened("delete a vector");
  }

  @Override
  public boolean contains(com.integrallis.memory.api.model.MemoryScope segment, String id) {
    return false;
  }

  @Override
  public Optional<float[]> vectorOf(
      com.integrallis.memory.api.model.MemoryScope segment, String id) {
    return Optional.empty();
  }

  @Override
  public int size() {
    return 0;
  }

  @Override
  public List<ScoredId> search(float[] query, int k, MemoryFilter filter) {
    throw unopened("search");
  }

  @Override
  public CommitResult commit() {
    return new CommitResult(0);
  }

  /**
   * Nothing was opened, so nothing was written to remove. But a persisted collection left unopened
   * still holds whatever text it held (#317): an erasure purge must not certify {@code PURGED} over
   * it, so with one on disk this throws and the purge stays pending for a process that opens it.
   */
  @Override
  public void compact() {
    collection
        .filter(com.integrallis.memory.store.vectors.VectorCollectionIndex::holdsCollection)
        .ifPresent(
            root -> {
              throw new IllegalStateException(
                  "the vector collection at "
                      + root
                      + " was not opened by this command, so an erasure purge cannot reach it"
                      + " (#317)");
            });
  }

  @Override
  public void clear() {
    throw unopened("clear an index");
  }

  @Override
  public void close() {
    // Nothing was opened.
  }
}
