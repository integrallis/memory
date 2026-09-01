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
package com.integrallis.memory.api.model;

import com.integrallis.memory.api.temporal.TemporalValidity;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;

/**
 * The central memory entity: an immutable record of one piece of content, its type, arbitrary
 * string metadata, its bi-temporal {@link TemporalValidity}, and access-tracking fields for
 * recency.
 *
 * <p>The embedding vector is deliberately <em>not</em> held here — it lives in the vector index
 * keyed by {@link #id()}, so a {@code MemoryRecord} stays a clean value type (no array breaking
 * equality) and the store maps between the two. Lifecycle transitions ({@link #withAccess}, {@link
 * #invalidate}, {@link #supersede}) return new records; instances are never mutated.
 *
 * @param id stable identifier; non-blank
 * @param type the kind of memory
 * @param content the memory text
 * @param metadata arbitrary string key/values; defensively copied and unmodifiable
 * @param validity the bi-temporal validity window
 * @param lastAccessedAt time of the most recent read
 * @param accessCount number of reads; non-negative
 */
public record MemoryRecord(
    String id,
    MemoryType type,
    String content,
    Map<String, String> metadata,
    TemporalValidity validity,
    Instant lastAccessedAt,
    long accessCount) {

  public MemoryRecord {
    id = requireNonBlank(id, "id");
    Objects.requireNonNull(type, "type");
    Objects.requireNonNull(content, "content");
    metadata = Map.copyOf(Objects.requireNonNull(metadata, "metadata"));
    Objects.requireNonNull(validity, "validity");
    Objects.requireNonNull(lastAccessedAt, "lastAccessedAt");
    if (accessCount < 0L) {
      throw new IllegalArgumentException("accessCount must be non-negative: " + accessCount);
    }
  }

  /**
   * Creates a new memory as of {@code now}: valid from now with both timelines open, last accessed
   * now, and a zero access count.
   */
  public static MemoryRecord create(
      String id, MemoryType type, String content, Map<String, String> metadata, Instant now) {
    Objects.requireNonNull(now, "now");
    return new MemoryRecord(
        id, type, content, metadata, TemporalValidity.startingAt(now, now), now, 0L);
  }

  /** When the memory was created (the start of its transaction timeline). */
  public Instant createdAt() {
    return validity.recordedAt();
  }

  /** Returns a copy marked as read at {@code at}, with the access count incremented. */
  public MemoryRecord withAccess(Instant at) {
    Objects.requireNonNull(at, "at");
    return new MemoryRecord(id, type, content, metadata, validity, at, accessCount + 1L);
  }

  /**
   * Returns a copy whose real-world validity is closed at {@code at} (see {@link
   * TemporalValidity}).
   */
  public MemoryRecord invalidate(Instant at) {
    return new MemoryRecord(
        id, type, content, metadata, validity.invalidate(at), lastAccessedAt, accessCount);
  }

  /** Returns a copy whose transaction window is closed at {@code transactionTime}. */
  public MemoryRecord supersede(Instant transactionTime) {
    return new MemoryRecord(
        id,
        type,
        content,
        metadata,
        validity.supersede(transactionTime),
        lastAccessedAt,
        accessCount);
  }

  /**
   * Whether this memory both held in the world and was known to the system at the given instants.
   */
  public boolean holdsAt(Instant eventTime, Instant transactionTime) {
    return validity.holdsAt(eventTime, transactionTime);
  }

  private static String requireNonBlank(String value, String name) {
    Objects.requireNonNull(value, name);
    if (value.isBlank()) {
      throw new IllegalArgumentException(name + " must not be blank");
    }
    return value;
  }
}
