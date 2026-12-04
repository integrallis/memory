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
package com.integrallis.memory.store.embedded;

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.query.ScoredId;
import com.integrallis.memory.api.store.CommitResult;
import com.integrallis.memory.api.store.VectorIndex;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * An exact {@link VectorIndex} that scores every candidate with cosine similarity.
 *
 * <p>It has no approximation and therefore no recall loss, which makes it two useful things: the
 * default index for small, single-node memory stores, and the <em>oracle</em> an approximate
 * implementation is measured against — an ANN index is correct when its results agree with this one
 * within a stated recall tolerance.
 *
 * <p>Vectors are normalised once on write, so a search is a dot product per candidate and scores
 * are invariant to magnitude. Filters are evaluated against the indexed {@link MemoryRecord} using
 * {@link MemoryFilter#matches(MemoryRecord)} — the reference semantics — and are applied
 * <em>before</em> ranking, so a filtered-out memory never consumes a result slot.
 */
public final class BruteForceVectorIndex implements VectorIndex {

  /** By segment and id (#500): ids are unique within a segment, not across segments. */
  private final Map<EntryKey, Entry> entries = new ConcurrentHashMap<>();

  private final AtomicLong generation = new AtomicLong();
  private final int dimension;

  /** Creates an index over vectors of {@code dimension} components. */
  public BruteForceVectorIndex(int dimension) {
    if (dimension <= 0) {
      throw new IllegalArgumentException("dimension must be positive: " + dimension);
    }
    this.dimension = dimension;
  }

  @Override
  public int dimension() {
    return dimension;
  }

  @Override
  public void upsert(MemoryRecord record, float[] vector) {
    Objects.requireNonNull(record, "record");
    Objects.requireNonNull(vector, "vector");
    requireDimension(vector.length, "vector");
    entries.put(EntryKey.of(record), new Entry(record, normalised(vector)));
  }

  @Override
  public boolean upsertRecord(MemoryRecord record) {
    Objects.requireNonNull(record, "record");
    return entries.computeIfPresent(
            EntryKey.of(record), (key, existing) -> new Entry(record, existing.vector()))
        != null;
  }

  @Override
  public boolean delete(MemoryScope segment, String id) {
    return entries.remove(EntryKey.of(segment, id)) != null;
  }

  @Override
  public boolean contains(MemoryScope segment, String id) {
    return entries.containsKey(EntryKey.of(segment, id));
  }

  @Override
  public Optional<float[]> vectorOf(MemoryScope segment, String id) {
    // Copied on the way out: the stored array is the index's own state.
    return Optional.ofNullable(entries.get(EntryKey.of(segment, id)))
        .map(entry -> entry.vector().clone());
  }

  @Override
  public int size() {
    return entries.size();
  }

  @Override
  public List<ScoredId> search(float[] query, int k, MemoryFilter filter) {
    Objects.requireNonNull(query, "query");
    Objects.requireNonNull(filter, "filter");
    requireDimension(query.length, "query");
    if (k <= 0) {
      throw new IllegalArgumentException("k must be positive: " + k);
    }

    var normalisedQuery = normalised(query);
    var hits = new ArrayList<ScoredId>();
    for (var entry : entries.values()) {
      if (filter.matches(entry.record())) {
        hits.add(new ScoredId(entry.record().id(), dot(normalisedQuery, entry.vector())));
      }
    }
    // Ties break on identifier so repeated searches cannot disagree.
    hits.sort(Comparator.comparingDouble(ScoredId::score).reversed().thenComparing(ScoredId::id));
    return List.copyOf(hits.subList(0, Math.min(k, hits.size())));
  }

  /**
   * Advances the generation. Writes are visible immediately in this implementation — there is no
   * staging buffer — but the generation still advances so readers and fenced writers can compare
   * positions exactly as they would against a staged store.
   */
  @Override
  public CommitResult commit() {
    return new CommitResult(generation.incrementAndGet());
  }

  @Override
  public void clear() {
    entries.clear();
  }

  /** Nothing durable: a deleted vector is already gone from the map. */
  @Override
  public void compact() {}

  @Override
  public void close() {
    entries.clear();
  }

  private void requireDimension(int length, String what) {
    if (length != dimension) {
      throw new IllegalArgumentException(
          what + " must have " + dimension + " components, got " + length);
    }
  }

  /**
   * Returns a unit-length copy, so similarity is a plain dot product. A zero vector has no
   * direction; it is left as-is and scores zero against everything.
   */
  private static float[] normalised(float[] vector) {
    double sumOfSquares = 0.0;
    for (var component : vector) {
      sumOfSquares += (double) component * component;
    }
    var copy = vector.clone();
    if (sumOfSquares > 0.0) {
      var norm = Math.sqrt(sumOfSquares);
      for (var i = 0; i < copy.length; i++) {
        copy[i] = (float) (copy[i] / norm);
      }
    }
    return copy;
  }

  private static float dot(float[] a, float[] b) {
    double sum = 0.0;
    for (var i = 0; i < a.length; i++) {
      sum += (double) a[i] * b[i];
    }
    return (float) sum;
  }

  /** An indexed memory: the record (for filtering) and its normalised embedding. */
  private record Entry(MemoryRecord record, float[] vector) {}
}
