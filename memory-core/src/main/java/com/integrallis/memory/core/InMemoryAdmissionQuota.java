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
import com.integrallis.memory.api.provenance.WriteAuthority;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * An in-memory admission quota with per-authority, per-segment limits (#56).
 *
 * <p>Each (authority, segment-key) pair has its own counter. When the counter reaches the limit,
 * further admissions from that authority into that segment are refused. Counters are never
 * decremented: the quota is a ceiling, not a token bucket. A server restart resets all counters,
 * which is acceptable for a first-line defence whose purpose is to bound burst injection, not to
 * enforce a long-term accounting.
 *
 * <p>The counters are exact under concurrent admission because they are incremented under the
 * store's write lock. The {@code ConcurrentHashMap} exists only so that different segments do not
 * block each other in the read-check path.
 */
public final class InMemoryAdmissionQuota implements AdmissionQuota {

  /** Key: {@code authority.name() + "|" + scope.segmentKey()}. */
  private final Map<String, AtomicLong> counts = new ConcurrentHashMap<>();

  private final long limit;

  /**
   * @param limit the maximum number of admissions per authority per segment; 0 means every
   *     admission is refused
   */
  public InMemoryAdmissionQuota(long limit) {
    if (limit < 0) {
      throw new IllegalArgumentException("limit must be non-negative: " + limit);
    }
    this.limit = limit;
  }

  @Override
  public String mayAdmit(WriteAuthority authority, MemoryScope scope) {
    var key = key(authority, scope);
    var current = counts.getOrDefault(key, new AtomicLong(0)).get();
    if (current >= limit) {
      return REFUSAL_PREFIX
          + ": "
          + authority
          + " has reached its limit of "
          + limit
          + " in "
          + scope.segmentKey();
    }
    return null;
  }

  @Override
  public void record(WriteAuthority authority, MemoryScope scope) {
    counts.computeIfAbsent(key(authority, scope), k -> new AtomicLong(0)).incrementAndGet();
  }

  @Override
  public String describe() {
    return "per-writer-per-segment max=" + limit + " counters=in-memory (reset on restart)";
  }

  /** The count for one (authority, segment) pair; useful in tests. */
  public long count(WriteAuthority authority, MemoryScope scope) {
    var counter = counts.get(key(authority, scope));
    return counter == null ? 0 : counter.get();
  }

  private static String key(WriteAuthority authority, MemoryScope scope) {
    return authority.name() + "|" + scope.segmentKey();
  }
}
