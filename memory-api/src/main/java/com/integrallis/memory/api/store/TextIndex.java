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
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.query.ScoredId;
import java.util.List;

/**
 * Lexical retrieval over memory text — the half of hybrid search that vector similarity is bad at.
 *
 * <p>Embeddings match meaning and miss exact tokens: an identifier, a product code, a surname, a
 * date. A keyword index finds those and nothing else, which is why the two are fused rather than
 * ranked against each other — see {@code ReciprocalRankFusion}, and note that the scores here are
 * not comparable to a vector index's.
 *
 * <p>As with {@link VectorIndex}, a memory is indexed with its record so an implementation can hold
 * the attributes a {@link MemoryFilter} constrains and evaluate the filter in its own engine.
 * However it is evaluated, the result must agree with {@link MemoryFilter#matches(MemoryRecord)}.
 */
public interface TextIndex extends AutoCloseable {

  /** Indexes a memory's text under its identifier, replacing any existing entry. */
  void index(MemoryRecord record);

  /**
   * Removes the entry for {@code id}.
   *
   * @return {@code true} if an entry was removed
   */
  boolean delete(String id);

  /** Whether an entry exists for {@code id}. */
  boolean contains(String id);

  /** The number of indexed memories. */
  int size();

  /**
   * The {@code k} best lexical matches for {@code query} among memories satisfying {@code filter},
   * ranked by descending score. A query matching nothing returns nothing.
   *
   * @throws IllegalArgumentException if {@code k} is not positive
   */
  List<ScoredId> search(String query, int k, MemoryFilter filter);

  /** The {@code k} best lexical matches across every indexed memory. */
  default List<ScoredId> search(String query, int k) {
    return search(query, k, MemoryFilter.any());
  }

  /**
   * Publishes staged writes.
   *
   * @return the generation now published
   */
  CommitResult commit();

  /** Removes every indexed memory. */
  void clear();

  /** Releases resources. */
  @Override
  void close();
}
