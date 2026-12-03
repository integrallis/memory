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

import com.integrallis.memory.api.admission.AdmissionQuota;
import com.integrallis.memory.api.model.MemoryScope;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * An in-memory admission quota with per-writer, per-segment limits (#56).
 *
 * <p>Each (writer, segment-key) pair has its own counter. When the counter reaches the limit,
 * further admissions from that writer into that segment are refused. Counters are never
 * decremented: the quota is a ceiling, not a token bucket. A server restart resets all counters,
 * which is acceptable for a first-line defence whose purpose is to bound burst injection, not to
 * enforce a long-term accounting.
 *
 * <p>The counters are exact under concurrent admission because they are incremented under the
 * store's write lock. The {@code ConcurrentHashMap} exists only so that different segments do not
 * block each other in the read-check path.
 */
public final class InMemoryAdmissionQuota implements AdmissionQuota {

  /**
   * One counter per (writer, segment), keyed by a record: a joined string let writer {@code w|t1}
   * in tenant {@code x} share a count with writer {@code w} in tenant {@code t1|x} (review of
   * #477).
   */
  private record Key(String writer, String segmentKey) {}

  private final Map<Key, AtomicLong> counts = new ConcurrentHashMap<>();

  private final long limit;

  /**
   * @param limit the maximum number of admissions per writer per segment; 0 means every admission
   *     is refused
   */
  public InMemoryAdmissionQuota(long limit) {
    if (limit < 0) {
      throw new IllegalArgumentException("limit must be non-negative: " + limit);
    }
    this.limit = limit;
  }

  @Override
  public String mayAdmit(String writer, MemoryScope scope) {
    var key = key(writer, scope);
    var current = counts.getOrDefault(key, new AtomicLong(0)).get();
    if (current >= limit) {
      return REFUSAL_PREFIX
          + ": "
          + writer
          + " has reached its limit of "
          + limit
          + " in "
          + scope.segmentKey();
    }
    return null;
  }

  @Override
  public void record(String writer, MemoryScope scope) {
    counts.computeIfAbsent(key(writer, scope), k -> new AtomicLong(0)).incrementAndGet();
  }

  @Override
  public String describe() {
    return "per-writer-per-segment max=" + limit + " counters=in-memory (reset on restart)";
  }

  /** The count for one (writer, segment) pair; useful in tests. */
  public long count(String writer, MemoryScope scope) {
    var counter = counts.get(key(writer, scope));
    return counter == null ? 0 : counter.get();
  }

  private static Key key(String writer, MemoryScope scope) {
    return new Key(writer, scope.segmentKey());
  }
}
