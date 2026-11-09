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

import java.time.Duration;
import java.util.List;
import java.util.Optional;

/**
 * A keyed document store with optional per-entry expiry — the persistence seam for memory records,
 * working-memory sessions, and derived artifacts.
 *
 * <p>Implementations are synchronous and are called on virtual threads; the memory core is a single
 * writer, so {@link #putIfAbsent} is the only compare-and-set an implementation must provide (it
 * backs exact-duplicate claim during ingest). Keys are opaque strings; callers impose their own
 * namespacing.
 *
 * <p>Time is supplied by the implementation rather than the interface: expiry is expressed as a
 * {@link Duration} at write time, and an implementation reads its own time source when deciding
 * whether an entry has expired. Tests inject a controllable time source, so expiry is
 * deterministic.
 */
public interface DocumentStore extends AutoCloseable {

  /** Stores {@code value} under {@code key}, replacing any existing entry. Never expires. */
  void put(String key, String value);

  /**
   * Stores {@code value} under {@code key} with a time-to-live, replacing any existing entry. The
   * entry stops being visible once {@code ttl} has elapsed.
   *
   * @throws IllegalArgumentException if {@code ttl} is zero or negative
   */
  void put(String key, String value, Duration ttl);

  /**
   * Stores {@code value} only if {@code key} is absent (or has expired).
   *
   * @return {@code true} if this call stored the value, {@code false} if an entry already existed
   */
  boolean putIfAbsent(String key, String value);

  /** The value for {@code key}, or empty if absent or expired. */
  Optional<String> get(String key);

  /** Whether a live (unexpired) entry exists for {@code key}. */
  boolean contains(String key);

  /**
   * Removes {@code key}.
   *
   * @return {@code true} if a live entry was removed
   */
  boolean delete(String key);

  /** The live keys beginning with {@code prefix}, in ascending key order. */
  List<String> keysWithPrefix(String prefix);

  /** The number of live entries. */
  int size();

  /** Removes every entry. */
  void clear();

  /**
   * Physically removes what {@link #delete}, overwrites and expiry left behind, so a removed
   * value's bytes are in no durable medium this store writes to once this returns (#317).
   *
   * <p>{@link #delete} only has to make a key unreadable; a store that appends a deletion record (a
   * log) still holds the value behind it. Segment erasure calls this after its deletions, inside
   * its exclusive section, and certifies a physical deletion on the strength of it. A store holding
   * nothing durable has nothing to remove and returns. Abstract rather than defaulted so that a
   * store with a durable medium cannot silently inherit a no-op.
   */
  void compact();

  /** Releases resources. Implementations that hold none may do nothing. */
  @Override
  void close();
}
