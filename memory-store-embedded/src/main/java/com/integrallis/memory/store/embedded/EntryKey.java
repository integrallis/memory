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
import java.util.Objects;

/**
 * What an in-memory index names an entry by: the record's segment key and its id (#500). Ids are
 * unique within a segment, not across segments, so the id alone would let one segment's write
 * replace, and its delete remove, another segment's entry.
 */
record EntryKey(String segmentKey, String id) {

  EntryKey {
    Objects.requireNonNull(segmentKey, "segmentKey");
    Objects.requireNonNull(id, "id");
  }

  static EntryKey of(MemoryRecord record) {
    return new EntryKey(record.scope().segmentKey(), record.id());
  }

  static EntryKey of(MemoryScope segment, String id) {
    return new EntryKey(Objects.requireNonNull(segment, "segment").segmentKey(), id);
  }
}
