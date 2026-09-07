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
package com.integrallis.memory.store.vectors;

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.query.ScoredId;
import com.integrallis.memory.api.store.CommitResult;
import com.integrallis.memory.api.store.VectorIndex;
import com.integrallis.vectors.core.Document;
import com.integrallis.vectors.core.SimilarityFunction;
import com.integrallis.vectors.db.SearchRequest;
import com.integrallis.vectors.db.VectorCollection;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Memory's {@link VectorIndex}, served by the Integrallis vectors library.
 *
 * <p><b>Why this exists.</b> The memory server ran its retrieval on {@code BruteForceVectorIndex} —
 * an exact scan over an in-memory array — while the flagship library in the same tree ships HNSW
 * over memory-mapped storage with Panama SIMD distance kernels. The mandate is that memory rides
 * {@code vectors} and {@code models} rather than reimplementing them, and this is where that
 * starts. See {@code docs/proposals/riding-vectors.md}.
 *
 * <p><b>The progression the mandate names is this class's constructor surface.</b> {@link
 * #inMemory} is embedded and VM-bound; {@link #persistentIn} is the MMAP-style storage vectors
 * already implements; distribution arrives later as an object store handed to the same builder,
 * which is how DartVault is reached — through vectors' own seam rather than a second storage stack
 * memory invents.
 *
 * <p><b>What is not decided here.</b> This binds the <em>vector</em> side only. Memory's system of
 * record is still a {@code DocumentStore} holding the encoded {@code MemoryRecord}, because
 * validity, invalidation claims and verification events are not typed scalars and {@code
 * MetadataValue} is. Whether records also move into vectors' storage is the open half of the
 * mandate, recorded in the proposal and deliberately not answered by writing code first.
 *
 * <p><b>Not yet the default, on purpose.</b> Brute force is exact; an ANN index trades recall for
 * speed. That trade is real and has to be measured on our data at our k before the server moves —
 * "ride vectors" is not "skip the measurement", and this project does not adopt a stage on
 * reputation.
 */
public final class VectorCollectionIndex implements VectorIndex {

  private final VectorCollection collection;
  private final int dimension;

  /**
   * A <em>cache</em> of vectors by id, because the collection has no point lookup.
   *
   * <p>The SPI must hand a vector back by id — {@code MaximalMarginalRelevance} diversifies by
   * taking dot products between stored vectors — and {@link VectorCollection} exposes only {@code
   * documents()}, a full scan. So one is kept here.
   *
   * <p><b>A cache, and nothing more.</b> The first version of this class treated it as the source
   * of truth: {@code size}, {@code contains} and the empty-check in {@code search} all read it
   * instead of the collection. That is invisible until a persistent collection is reopened, at
   * which point the map is empty, every search short-circuits to no results, and a store that has
   * its data on disk reports itself empty. It is exactly the mistake the mandate exists to prevent
   * — keeping a private copy of what the library already holds — and it took a restart test to see
   * it. Authoritative answers now come from the collection; this only accelerates the one question
   * the collection cannot answer cheaply, and is hydrated from it when cold.
   */
  private final ConcurrentHashMap<String, float[]> vectors = new ConcurrentHashMap<>();

  private final AtomicLong generation = new AtomicLong();

  private VectorCollectionIndex(VectorCollection collection, int dimension) {
    this.collection = Objects.requireNonNull(collection, "collection");
    this.dimension = dimension;
  }

  /**
   * The metric memory's scoring already assumes.
   *
   * <p>Not a default worth leaving to the builder: {@code BruteForceVectorIndex} normalises on
   * write and scores a dot product, which is cosine, and every threshold in {@code
   * RetrievalSettings} — the similarity floor, the near-duplicate bound — is calibrated against
   * numbers on that scale. A collection built with a different metric would return plausible scores
   * that silently mean something else.
   */
  private static final SimilarityFunction METRIC = SimilarityFunction.COSINE;

  /** Embedded and VM-bound: nothing on disk, the first rung of the mandate's progression. */
  public static VectorCollectionIndex inMemory(int dimension) {
    return new VectorCollectionIndex(
        VectorCollection.builder().dimension(dimension).metric(METRIC).build(), dimension);
  }

  /**
   * Persistent, memory-mapped, under {@code storageRoot} — the second rung.
   *
   * <p>This is the storage vectors already implements and memory does not: {@code
   * FileDocumentStore} is a log with no mapping. Nothing here reimplements it.
   */
  public static VectorCollectionIndex persistentIn(Path storageRoot, int dimension) {
    Objects.requireNonNull(storageRoot, "storageRoot");
    return new VectorCollectionIndex(
        VectorCollection.builder()
            .dimension(dimension)
            .metric(METRIC)
            .storagePath(storageRoot)
            .build(),
        dimension);
  }

  /** Wraps a collection a caller configured themselves — quantization, index type, object store. */
  public static VectorCollectionIndex over(VectorCollection collection, int dimension) {
    return new VectorCollectionIndex(collection, dimension);
  }

  @Override
  public int dimension() {
    return dimension;
  }

  @Override
  public void upsert(MemoryRecord record, float[] vector) {
    Objects.requireNonNull(record, "record");
    Objects.requireNonNull(vector, "vector");
    if (vector.length != dimension) {
      throw new IllegalArgumentException(
          "vector has " + vector.length + " dimensions, index has " + dimension);
    }
    var unit = normalised(vector);
    collection.upsert(
        new Document(record.id(), unit, record.content(), MemoryFilters.metadataOf(record)));
    vectors.put(record.id(), unit);
  }

  /**
   * Refreshes a record's filterable attributes without re-embedding it.
   *
   * <p>The common write on this path is not an ingest: it is an invalidation, a verification or an
   * access-time touch, none of which change the text and so none of which should pay for an
   * embedding. Returns false when the id is unknown rather than inventing a zero vector, because a
   * record with no embedding would be silently unreachable by search.
   */
  @Override
  public boolean upsertRecord(MemoryRecord record) {
    Objects.requireNonNull(record, "record");
    var existing = vectorOf(record.id()).orElse(null);
    if (existing == null) {
      return false;
    }
    collection.upsert(
        new Document(record.id(), existing, record.content(), MemoryFilters.metadataOf(record)));
    return true;
  }

  @Override
  public boolean delete(String id) {
    Objects.requireNonNull(id, "id");
    vectors.remove(id);
    return collection.delete(id);
  }

  @Override
  public boolean contains(String id) {
    Objects.requireNonNull(id, "id");
    return collection.contains(id);
  }

  @Override
  public Optional<float[]> vectorOf(String id) {
    Objects.requireNonNull(id, "id");
    var cached = vectors.get(id);
    if (cached != null) {
      return Optional.of(cached.clone());
    }
    if (!collection.contains(id)) {
      return Optional.empty();
    }
    // Present in the collection but not cached: a reopened persistent collection, whose vectors
    // are on disk and whose cache is cold. Pay the one full scan and keep the result.
    hydrate();
    return Optional.ofNullable(vectors.get(id)).map(float[]::clone);
  }

  @Override
  public int size() {
    return collection.size();
  }

  /**
   * Fills the cache from the collection, which is the only way to read vectors back by id.
   *
   * <p>{@code documents()} hydrates from the mapping for a persistent collection, so this is a real
   * read of the whole generation. Done once on the first miss rather than eagerly at open, because
   * a store that is only ever searched never needs it — and searching is what a memory server
   * mostly does.
   */
  private void hydrate() {
    for (var document : collection.documents()) {
      var vector = document.vector();
      if (vector != null) {
        vectors.putIfAbsent(document.id(), vector.clone());
      }
    }
  }

  @Override
  public List<ScoredId> search(float[] query, int k, MemoryFilter filter) {
    Objects.requireNonNull(query, "query");
    Objects.requireNonNull(filter, "filter");
    if (k <= 0) {
      throw new IllegalArgumentException("k must be positive: " + k);
    }
    if (query.length != dimension) {
      throw new IllegalArgumentException(
          "query has " + query.length + " dimensions, index has " + dimension);
    }
    if (collection.size() == 0) {
      return List.of();
    }
    // Over-fetch by exactly the tombstone count. A collection keeps superseded versions until it
    // is compacted, and the engine returns them among the top-k before dropping them -- so a
    // single rewritten record made a k=1 search return NOTHING while k=10 was fine. Found by the
    // conformance suite, and it would have been near-invisible in production: results quietly
    // short, worst at the small k that matters most.
    //
    // This is not an incidental detail of the binding. Memory rewrites records constantly --
    // invalidate, verify, supersede, and the access-time write-back on every recall -- so it
    // generates tombstones at a rate a vector database does not usually see.
    var tombstones = Math.max(0, collection.physicalSize() - collection.size());
    var request =
        SearchRequest.builder(normalised(query), Math.max(k, k + tombstones))
            .filter(MemoryFilters.toFilter(filter))
            .includeVector(false)
            .includeText(false)
            .includeMetadata(false)
            .build();
    var hits = collection.search(request).hits();
    var out = new ArrayList<ScoredId>(Math.min(k, hits.size()));
    for (var hit : hits) {
      if (out.size() == k) {
        break;
      }
      out.add(new ScoredId(hit.id(), hit.score()));
    }
    return List.copyOf(out);
  }

  /**
   * Publishes staged writes onto the collection's own generation boundary.
   *
   * <p>The SPI documents writes as staged until this call, "mirroring the generation model of the
   * underlying store" — written before any implementation had one. The vectors collection is that
   * store, so the commit itself is a pass-through rather than an emulation.
   *
   * <p>The <em>number</em> is not passed through. {@link CommitResult} promises a generation
   * "increasing by one per commit", and the collection's own generation advances on its own
   * schedule — segment flushes, compactions — so returning it would satisfy the type and break the
   * contract. A reader using it to tell whether it is behind would be told wrong. Counted here
   * instead, which is exactly what the contract asks for and nothing more.
   */
  @Override
  public CommitResult commit() {
    collection.commit();
    // Over-fetching keeps results correct however many tombstones there are; this keeps their
    // number from growing without bound. At twice the live size the rebuild is amortised -- each
    // compaction at least halves the ratio, so the cost per rewrite stays constant.
    if (collection.physicalSize() > 2 * Math.max(1, collection.size())) {
      collection.compact();
    }
    return new CommitResult(generation.incrementAndGet());
  }

  /**
   * A unit-length copy, so a dot product between two of these is a cosine similarity.
   *
   * <p>Normalised here rather than left to the collection's {@code normalizeCosineVectors}: the SPI
   * contract requires {@code vectorOf} to hand back a unit vector — {@code
   * MaximalMarginalRelevance} diversifies by taking dot products between stored vectors and would
   * otherwise be weighting by magnitude — and what a caller reads back has to be what was scored.
   *
   * <p>A zero vector has no direction and is left alone, scoring zero against everything, which is
   * what brute force does and what the contract expects.
   */
  private static float[] normalised(float[] vector) {
    double sum = 0.0;
    for (var v : vector) {
      sum += (double) v * v;
    }
    if (sum == 0.0) {
      return vector.clone();
    }
    var magnitude = Math.sqrt(sum);
    var unit = new float[vector.length];
    for (var i = 0; i < vector.length; i++) {
      unit[i] = (float) (vector[i] / magnitude);
    }
    return unit;
  }

  @Override
  public void clear() {
    // Ids from the collection, not the cache: after a reopen the cache is cold and clearing it
    // would leave the collection full while reporting success.
    for (var document : collection.documents()) {
      collection.delete(document.id());
    }
    vectors.clear();
    collection.commit();
  }

  @Override
  public void close() {
    collection.close();
    vectors.clear();
  }
}
