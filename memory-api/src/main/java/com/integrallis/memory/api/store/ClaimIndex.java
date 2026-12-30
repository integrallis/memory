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
import java.util.List;
import java.util.Set;

/**
 * Scoped candidate IDs for derived claim graphs. Entries are lookup hints, never authority: callers
 * must hydrate the current record and apply erasure, validity and access checks before using an
 * endpoint, predicate or edge. Implementations return IDs in ascending order.
 */
public interface ClaimIndex {
  /** Replaces this record's endpoint/predicate entries, including removal of an old claim shape. */
  void index(MemoryRecord record);

  /** Removes only these IDs in the named segment, including their vocabulary entries. */
  void remove(MemoryScope scope, Set<String> ids);

  /** Discards a segment's entire lookup before rebuilding it from visible durable records. */
  void clear(MemoryScope scope);

  /** Candidate claims with an endpoint or predicate named by the query. */
  List<String> matching(MemoryScope scope, String query);

  /** Candidate claims incident to this entity, in either direction. */
  List<String> incident(MemoryScope scope, String entity);
}
