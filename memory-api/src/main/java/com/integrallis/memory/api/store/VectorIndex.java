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
package com.integrallis.memory.api.store;

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.query.ScoredId;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Semantic retrieval over memory embeddings.
 *
 * <p>A memory is indexed with the record it belongs to, not just its identifier, so an
 * implementation can keep the attributes a {@link MemoryFilter} constrains — type, validity window,
 * importance, metadata — beside the vector and evaluate the filter in its own engine. That is what
 * lets a point-in-time query prune at the storage layer instead of over-fetching and filtering in
 * the client. However it is evaluated, the result must agree with {@link
 * MemoryFilter#matches(MemoryRecord)}.
 *
 * <p>Writes are staged until {@link #commit()}, mirroring the generation model of the underlying
 * vector store: readers see a consistent snapshot and never a half-written batch.
 *
 * <p><b>An entry is named by its record's segment and id, never by the id alone (#500).</b> Record
 * ids are unique within a segment ({@link MemoryScope#segmentKey()}) and not across segments: the
 * summary tier numbers its summaries per segment, and a library caller chooses its own ids. So
 * every lookup by id takes the segment too, and an upsert in one segment never replaces, and a
 * delete never removes, another segment's entry under the same id. {@link #search} returns bare
 * ids; a filter that names a scope returns that segment's entries only, and one that names none may
 * return the same id once for each segment holding it.
 */
public interface VectorIndex extends AutoCloseable {

  /** The dimensionality every indexed vector must have. */
  int dimension();

  /**
   * Indexes {@code record} under its segment and identifier with {@code vector}, replacing any
   * existing entry for that segment and identifier and no other.
   *
   * @throws IllegalArgumentException if the vector's length is not {@link #dimension()}
   */
  void upsert(MemoryRecord record, float[] vector);

  /**
   * Refreshes the filterable attributes of an already-indexed memory, leaving its embedding
   * unchanged.
   *
   * <p>Memories change without their meaning changing: importance is rescored, a validity window is
   * closed. Re-embedding for those would be wasteful, and requiring the caller to supply the
   * original vector would force it to keep a copy the index already holds.
   *
   * <p><b>Access bookkeeping is not an indexed attribute.</b> The store does not call this when a
   * recall records an access, because {@code lastAccessedAt} and {@code accessCount} are the only
   * fields an access changes and an index has no use for them: no {@link MemoryFilter} constrains
   * either. An implementation must not store or filter on them, or it will serve stale values.
   *
   * @return {@code true} if the memory was indexed and its attributes were refreshed; {@code false}
   *     if no entry exists for the record's segment and identifier, in which case nothing is stored
   */
  boolean upsertRecord(MemoryRecord record);

  /**
   * Whether the entry for {@code record} was written in an encoding older than the one this index
   * writes now, so that it cannot answer every {@link MemoryFilter} exactly until {@link
   * #upsertRecord} rewrites it from the record (#500, #501). The index alone cannot rewrite such an
   * entry, because the fields it lacks come from the record; the store's reindex, which holds the
   * records, asks this of each one and rewrites those that answer true.
   *
   * <p>False by default, and for an index that keeps nothing across a restart.
   */
  default boolean needsRefresh(MemoryRecord record) {
    return false;
  }

  /**
   * Whether the vector stored for {@code record} cannot be trusted to be the record's own, so the
   * store's reindex must embed the record again rather than keep it (review of #505). An index that
   * keyed entries by the bare id before #500 may hold, under a record's id, a vector another
   * segment wrote: one segment's upsert replaced the other's entry, and a later attribute refresh
   * by the first segment kept the second's vector under the first's attributes. Checked before
   * {@link #needsRefresh}; a record this answers true for is upserted with a fresh embedding.
   *
   * <p>False by default, and for an index that keeps nothing across a restart.
   */
  default boolean needsReembedding(MemoryRecord record) {
    return false;
  }

  /**
   * Removes the entry for {@code id} in {@code segment}'s segment; another segment's entry under
   * the same id stays.
   *
   * @param segment any scope of the segment; agent and session narrowing are ignored
   * @return {@code true} if an entry was removed
   */
  boolean delete(MemoryScope segment, String id);

  /**
   * Whether an entry exists for {@code id} in {@code segment}'s segment.
   *
   * @param segment any scope of the segment; agent and session narrowing are ignored
   */
  boolean contains(MemoryScope segment, String id);

  /**
   * The embedding indexed for {@code id} in {@code segment}'s segment, or empty if none is.
   *
   * <p>Returned unit-length, so a dot product between two of them is their cosine similarity. That
   * is what a diversity re-rank needs: comparing candidates to each other rather than to the query.
   * Implementations return a copy — a caller must not be able to corrupt the index by mutating what
   * it reads.
   *
   * @param segment any scope of the segment; agent and session narrowing are ignored
   */
  Optional<float[]> vectorOf(MemoryScope segment, String id);

  /** The number of indexed memories. */
  int size();

  /**
   * The {@code k} best matches for {@code query} among memories satisfying {@code filter}, ranked
   * by descending score. Fewer than {@code k} results are returned when fewer match.
   *
   * @throws IllegalArgumentException if the query length is not {@link #dimension()} or {@code k}
   *     is not positive
   */
  List<ScoredId> search(float[] query, int k, MemoryFilter filter);

  /** The {@code k} best matches for {@code query} across every indexed memory. */
  default List<ScoredId> search(float[] query, int k) {
    return search(query, k, MemoryFilter.any());
  }

  /**
   * The embedding space this index is bound to, as the index itself records it.
   *
   * <p>Flat and string-keyed so a server can report it without knowing the storage library: an
   * index that records which model filled it returns at least {@code model}, {@code version} and
   * {@code hash}; one that records nothing returns an empty map, which a report must show as "none"
   * rather than omit, because an index that cannot say which model filled it cannot refuse another.
   */
  default Map<String, String> embeddingSpace() {
    return Map.of();
  }

  /**
   * What opening this index's storage found and did, as flat strings: for example, how many times
   * damaged storage was discarded and where its non-content report is (#339). Reported on the
   * server's {@code /config} so that an index recovered from damage, and rebuilt from the document
   * store, is visible rather than silent. Empty for an index with nothing on disk.
   */
  default Map<String, String> diagnostics() {
    return Map.of();
  }

  /**
   * Publishes staged writes so subsequent searches observe them.
   *
   * @return the generation now published — increasing by one per commit, so a reader can tell
   *     whether it is behind
   */
  CommitResult commit();

  /** Removes every indexed memory. */
  void clear();

  /**
   * Physically removes every deleted memory's vector, text and attributes from whatever durable
   * medium this index writes to — tombstoned slots and any earlier generations kept on disk alike —
   * so none of it is readable from storage once this returns (#317). Call it after {@link
   * #commit()}; an index that stages writes may commit them first.
   *
   * <p>{@link #delete} only has to make a memory unsearchable. Segment erasure calls this after its
   * deletions, inside its exclusive section. An index holding nothing durable has nothing to remove
   * and returns. Abstract rather than defaulted so that an index with a durable medium cannot
   * silently inherit a no-op.
   */
  void compact();

  /** Releases resources. */
  @Override
  void close();
}
