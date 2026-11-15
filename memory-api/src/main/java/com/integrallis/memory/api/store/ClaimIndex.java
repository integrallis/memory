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
import java.time.Instant;
import java.util.List;

/**
 * An inverted index for claim-shaped memories per segment (#388), mapping entities and predicates
 * to the records that carry them. This is the lookup that replaces a full-segment scan when
 * assembling a claim graph (ClaimGraph in memory-core) only for a seed neighbourhood.
 *
 * <p>Every claim edge (a record carrying {@code subject}, {@code predicate} and {@code object}) is
 * indexed by its subject and its object. Queries — seeding a graph walk from entities named in the
 * question or in a retrieval result — read only the indexed neighbourhood instead of the whole
 * segment.
 *
 * <p>The index is maintained by the {@link DocumentStore} implementation alongside the segment. It
 * is not authoritative: admission, supersession and erasure write to the segment; the store calls
 * {@link #upsert(MemoryRecord)} and {@link #remove(MemoryRecord)} to keep the index in step. A
 * query-time assembly from a stale index is bounded by the same validity check that the full-scan
 * assembly already does.
 */
public interface ClaimIndex {

  /** Adds or replaces a record in the index for its segment. */
  void upsert(MemoryRecord record);

  /** Removes a record from the index. */
  void remove(MemoryRecord record);

  /** All claim-shaped records in the scope whose {@code subject} matches (after normalisation). */
  List<MemoryRecord> bySubject(MemoryScope scope, String subject, Instant believedAt);

  /** All claim-shaped records in the scope whose {@code object} matches (after normalisation). */
  List<MemoryRecord> byObject(MemoryScope scope, String object, Instant believedAt);

  /** All claim-shaped records in the scope with the given predicate. */
  List<MemoryRecord> byPredicate(MemoryScope scope, String predicate, Instant believedAt);
}
